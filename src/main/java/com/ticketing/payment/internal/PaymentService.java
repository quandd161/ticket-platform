package com.ticketing.payment.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.order.OrderApi;
import com.ticketing.payment.PaymentApi;
import com.ticketing.payment.PaymentTarget;
import com.ticketing.payment.PaymentTarget.Kind;
import com.ticketing.payment.internal.GatewayClient.CreateTxn;
import com.ticketing.payment.internal.GatewayClient.Txn;
import com.ticketing.payment.internal.GatewayClient.TxnStatus;
import com.ticketing.payment.internal.Payment.Status;
import com.ticketing.region.Standby;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Tiền chỉ được giữ (SUCCEEDED) khi đơn nhận nó; mọi khoản tiền khác đã về đều đi vào REFUND_PENDING (ADR-0011).
 * Webhook và đối soát dùng chung {@link #applyResult}.
 */
@Service
class PaymentService implements PaymentApi {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    /** Gồm cả FAILED: tiền có thể về sau khi ta đã coi giao dịch là hỏng. */
    private static final Set<Status> CAN_RECEIVE_MONEY = Set.of(Status.INITIATED, Status.FAILED);

    private static final Set<Status> CAN_BE_REFUNDED = Set.of(Status.INITIATED, Status.FAILED, Status.RECEIVED);
    /** Đơn đã có tiền; khoản thứ hai phải hoàn lại. */
    private static final Set<Status> ACCEPTED = Set.of(Status.RECEIVED, Status.SUCCEEDED);

    record Webhook(String eventId, String providerTxnId, UUID merchantRef, long amount, TxnStatus status) {
    }

    private final PaymentRepository repo;
    private final OrderApi orders;
    private final Map<Kind, PaymentTarget> targets;
    private final GatewayClient gateway;
    private final Notifications notifications;
    private final PaymentProperties props;
    private final TransactionTemplate tx;
    private final Standby standby;
    private final Clock clock;
    private final MeterRegistry meters;

    PaymentService(PaymentRepository repo, OrderApi orders, List<PaymentTarget> targets, GatewayClient gateway, Notifications notifications,
            PaymentProperties props, TransactionTemplate tx, Standby standby, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.orders = orders;
        this.targets = targets.stream().collect(Collectors.toMap(PaymentTarget::kind, t -> t));
        this.gateway = gateway;
        this.notifications = notifications;
        this.props = props;
        this.tx = tx;
        this.standby = standby;
        this.clock = clock;
        this.meters = meters;
    }

    /**
     * Mở (hoặc lấy lại) giao dịch đang chờ của đơn. Ghi payment trước rồi mới gọi cổng, ngoài transaction: cổng chậm không
     * giữ connection DB, và cổng lỗi thì gọi lại với cùng mã tham chiếu.
     */
    Payment start(Kind kind, UUID orderId, long userId) {
        var order = targets.get(kind).startPayment(orderId, userId);
        Payment payment = repo.findOpen(orderId).orElseGet(() -> {
            UUID id = Ids.uuidV7();
            try {
                repo.insertInitiated(id, kind, orderId, order.amount(), order.currency());
                count("initiated");
                return repo.find(id).orElseThrow();
            } catch (DuplicateKeyException e) {
                return repo.findOpen(orderId).orElseThrow(() -> e); // bấm hai lần: dùng chung giao dịch của bản thắng
            }
        });
        if (payment.redirectUrl() == null) {
            standby.awaitCopied(); // từ đây khách trả tiền được: vùng nào lên thay cũng phải biết giao dịch này để đối soát
            Txn txn = gateway.create(new CreateTxn(payment.id(), payment.amount(), payment.currency(), order.expiresAt(), props.webhookUrl()));
            repo.saveTransaction(payment.id(), txn.providerTxnId(), txn.redirectUrl());
        }
        return repo.find(payment.id()).orElseThrow();
    }

    /** Ném lỗi → rollback cả dòng khử trùng → cổng gửi lại. */
    void onWebhook(Webhook event, String payload) {
        tx.executeWithoutResult(status -> {
            if (!repo.recordEvent(event.eventId(), payload)) {
                count("webhook-duplicate");
                return;
            }
            applyResult(event.merchantRef(), event.status(), event.amount());
        });
    }

    /** Kết quả thấy ở sao kê của cổng, như một webhook tới muộn. */
    void applyResult(UUID paymentId, Txn txn) {
        tx.executeWithoutResult(status -> applyResult(paymentId, txn.status(), txn.amount()));
    }

    /** Chạy trong transaction. Idempotent. */
    private void applyResult(UUID paymentId, TxnStatus result, long amount) {
        UUID orderId = repo.find(paymentId).orElseThrow(() -> BusinessException.notFound("payment", paymentId)).orderId();
        List<Payment> all = repo.lockAllOfOrder(orderId);
        Payment payment = all.stream().filter(p -> p.id().equals(paymentId)).findFirst().orElseThrow();
        switch (result) {
            case SUCCEEDED -> {
                if (CAN_RECEIVE_MONEY.contains(payment.status())) {
                    receiveMoney(payment, amount, all.stream().anyMatch(p -> ACCEPTED.contains(p.status())));
                }
            }
            case FAILED, EXPIRED -> {
                if (repo.transition(paymentId, Set.of(Status.INITIATED), Status.FAILED, null)) {
                    targets.get(payment.kind()).paymentFailed(orderId);
                    count("failed");
                }
            }
            case PENDING, REFUNDED -> { }
        }
    }

    private void receiveMoney(Payment payment, long amount, boolean orderAlreadyPaid) {
        if (orderAlreadyPaid) {
            refund(payment, "duplicate-payment");
        } else if (amount != payment.amount()) {
            log.error("Payment {} expected {} but the gateway charged {}", payment.id(), payment.amount(), amount);
            refund(payment, "amount-mismatch");
            if (payment.status() == Status.INITIATED) {
                targets.get(payment.kind()).paymentFailed(payment.orderId());
            }
        } else {
            settle(payment, targets.get(payment.kind()).paymentSucceeded(payment.orderId()), CAN_RECEIVE_MONEY);
        }
    }

    private void settle(Payment payment, OrderApi.PaymentOutcome outcome, Set<Status> from) {
        switch (outcome) {
            case PAID -> {
                if (repo.transition(payment.id(), from, Status.SUCCEEDED, null)) {
                    count("succeeded");
                }
            }
            case CONFIRMING -> repo.transition(payment.id(), from, Status.RECEIVED, null);
            case TOO_LATE -> refund(payment, "order-closed");
        }
    }

    @Override
    public void saleDecided(UUID orderId, boolean sold) {
        tx.executeWithoutResult(status -> {
            var waiting = repo.lockAllOfOrder(orderId).stream().filter(p -> p.status() == Status.RECEIVED).findFirst();
            var outcome = orders.saleDecided(orderId, sold);
            waiting.ifPresent(p -> settle(p, outcome, Set.of(Status.RECEIVED)));
        });
    }

    @Override
    public void payOut(UUID reference, long userId, long amount, String currency) {
        gateway.payOut(new GatewayClient.Payout(reference, userId, amount, currency));
        count("paid-out");
    }

    private void refund(Payment payment, String reason) {
        if (repo.transition(payment.id(), CAN_BE_REFUNDED, Status.REFUND_PENDING, reason)) {
            count("refund-" + reason);
        }
    }

    /** Hỏi cổng về các payment chưa có kết quả (webhook mất, hoặc app chết giữa chừng). @return số payment đã hỏi */
    int reconcile() {
        return forEach(Status.INITIATED, clock.instant().minus(props.reconcileAfter()), p -> {
            var txn = gateway.find(p.id());
            // Cổng không biết giao dịch: lời gọi tạo chưa từng tới nơi, nên user chưa thể trả tiền.
            TxnStatus result = txn.map(Txn::status).orElse(TxnStatus.FAILED);
            if (result == TxnStatus.PENDING) {
                return; // user chưa trả tiền: không cần đụng tới DB
            }
            tx.executeWithoutResult(s -> applyResult(p.id(), result, txn.map(Txn::amount).orElse(0L)));
            count("reconciled");
        });
    }

    /** Hoàn mọi khoản đang chờ. Lỗi thì lần sau thử lại; cổng bỏ qua yêu cầu trùng. @return số payment đã thử */
    int refundPending() {
        return forEach(Status.REFUND_PENDING, clock.instant(), p -> {
            gateway.refund(p.id());
            tx.executeWithoutResult(s -> {
                if (repo.transition(p.id(), Set.of(Status.REFUND_PENDING), Status.REFUNDED, null)) {
                    notifications.enqueue(List.of(refundNotice(p)));
                    count("refunded");
                }
            });
        });
    }

    private Message refundNotice(Payment p) {
        return new Message(targets.get(p.kind()).buyerOf(p.orderId()), Priority.HIGH, "refund:" + p.id(), "Đã hoàn tiền cho đơn " + p.orderId(),
                "Khoản %,d %s của đơn %s đã được hoàn lại. Tiền về tài khoản theo thời gian xử lý của ngân hàng.".formatted(p.amount(), p.currency(), p.orderId()),
                clock.instant(), null);
    }

    /**
     * Duyệt theo con trỏ, nên payment lỗi hoặc còn chờ ở đầu hàng không chặn các payment sau. Mỗi trang xử lý song song có
     * giới hạn; xong cả trang mới sang trang sau.
     */
    private int forEach(Status status, Instant before, Consumer<Payment> action) {
        var timer = Timer.start(meters);
        int n = 0;
        Payment after = null;
        List<Payment> page;
        do {
            page = repo.unfinished(status, before, after, props.jobBatchSize());
            if (page.isEmpty()) {
                break;
            }
            if (status == Status.REFUND_PENDING) {
                standby.awaitCopied(); // vùng khác đã lên thay thì có thể đã bán vé cho khoản này: không có xác nhận của nó thì không hoàn
            }
            try (var workers = Executors.newFixedThreadPool(props.jobConcurrency(), Thread.ofVirtual().factory())) {
                for (Payment p : page) {
                    workers.execute(() -> {
                        try {
                            action.accept(p);
                        } catch (RuntimeException e) {
                            log.warn("Payment {} ({}) will be retried: {}", p.id(), status, e.toString());
                        }
                    });
                }
            }
            after = page.getLast();
            n += page.size();
        } while (page.size() == props.jobBatchSize());
        if (n > 0) {
            timer.stop(meters.timer("ticketing.payment.job", "status", status.name()));
        }
        return n;
    }

    private void count(String outcome) {
        meters.counter("ticketing.payments", "outcome", outcome).increment();
    }
}
