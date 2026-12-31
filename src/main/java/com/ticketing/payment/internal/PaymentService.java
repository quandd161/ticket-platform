package com.ticketing.payment.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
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
import com.ticketing.payment.internal.PaymentRepository.Refund;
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
        if (payment.amount() == 0) { // voucher giảm hết: không có gì để thu, cũng không phụ thuộc cổng còn sống hay không
            tx.executeWithoutResult(status -> applyResult(payment.id(), TxnStatus.SUCCEEDED, 0));
            return repo.find(payment.id()).orElseThrow();
        }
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

    // ---------- hoàn tiền của đơn đã nhận (ADR-0026) ----------

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void refundPart(UUID reference, UUID orderId, long userId, long amount, String reason) {
        var held = repo.lockAccepted(List.of(orderId)).stream().filter(a -> a.refundable() >= amount).findFirst()
                .orElseThrow(() -> new BusinessException(HttpStatus.CONFLICT, "not-refundable", "This order has no such amount left to refund"));
        repo.requestRefunds(List.of(new Refund(reference, held.paymentId(), userId, amount, reason, clock.instant())));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void refundRest(Map<UUID, Long> payers, String reason) {
        var held = repo.lockAccepted(payers.keySet());
        Instant now = clock.instant();
        repo.requestRefunds(held.stream().filter(a -> a.refundable() > 0)
                .map(a -> new Refund(Ids.uuidV7(), a.paymentId(), payers.get(a.orderId()), a.refundable(), reason, now)).toList());
        repo.markFreeAsRefunded(held.stream().map(PaymentRepository.Accepted::paymentId).toList());
    }

    @Override
    public boolean refundSent(UUID reference) {
        return repo.isRefundSent(reference);
    }

    /** Gửi các lệnh hoàn sang cổng. Lỗi thì lần sau thử lại với cùng mã. @return số lệnh đã thử */
    int sendRefunds() {
        return forEach("REFUND", true, repo::pendingRefunds, r -> {
            gateway.refund(r.id(), r.paymentId(), r.amount());
            tx.executeWithoutResult(s -> {
                if (repo.refundSent(r)) {
                    Payment p = repo.find(r.paymentId()).orElseThrow();
                    notifications.enqueue(List.of(refundNotice(r.id(), r.userId(), Priority.BULK, r.amount(), p)));
                    count("refunded-part");
                }
            });
        });
    }

    /** Gửi lại mọi lệnh hoàn đã ghi của khoản này; cổng bỏ qua lệnh nó đã làm. @return false nếu khoản này không có lệnh nào */
    boolean resendRefunds(UUID paymentId) {
        var refunds = repo.refundsOf(paymentId);
        refunds.forEach(r -> gateway.refund(r.id(), paymentId, r.amount()));
        return !refunds.isEmpty();
    }

    private void refund(Payment payment, String reason) {
        if (repo.transition(payment.id(), CAN_BE_REFUNDED, Status.REFUND_PENDING, reason)) {
            count("refund-" + reason);
        }
    }

    /** Hỏi cổng về các payment chưa có kết quả (webhook mất, hoặc app chết giữa chừng). @return số payment đã hỏi */
    int reconcile() {
        Instant before = clock.instant().minus(props.reconcileAfter());
        return forEach("INITIATED", false, (Payment after, Integer limit) -> repo.unfinished(Status.INITIATED, before, after, limit), p -> {
            if (p.amount() == 0) { // app chết ngay trước lúc chốt
                tx.executeWithoutResult(s -> applyResult(p.id(), TxnStatus.SUCCEEDED, 0));
                return;
            }
            gateway.awaitClosed(props.jobInterval()); // bỏ cả vòng thì webhook mất bị phát hiện muộn hơn ân hạn của đơn, và vé đã trả tiền bị thu hồi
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

    /** Hoàn mọi khoản đơn không nhận. Lỗi thì lần sau thử lại; cổng bỏ qua yêu cầu trùng. @return số payment đã thử */
    int refundPending() {
        Instant before = clock.instant();
        return forEach("REFUND_PENDING", true, (Payment after, Integer limit) -> repo.unfinished(Status.REFUND_PENDING, before, after, limit), p -> {
            if (p.amount() == 0) {
                repo.transition(p.id(), Set.of(Status.REFUND_PENDING), Status.REFUNDED, null);
                return;
            }
            gateway.refundRest(p.id());
            tx.executeWithoutResult(s -> {
                if (repo.transition(p.id(), Set.of(Status.REFUND_PENDING), Status.REFUNDED, null)) {
                    notifications.enqueue(List.of(refundNotice(p.id(), targets.get(p.kind()).buyerOf(p.orderId()), Priority.HIGH, p.amount(), p)));
                    count("refunded");
                }
            });
        });
    }

    private Message refundNotice(UUID reference, long userId, Priority priority, long amount, Payment p) {
        return new Message(userId, priority, "refund:" + reference, "Đã hoàn tiền cho đơn " + p.orderId(),
                "Khoản %,d %s của đơn %s đã được hoàn lại. Tiền về tài khoản theo thời gian xử lý của ngân hàng.".formatted(amount, p.currency(), p.orderId()),
                clock.instant(), null);
    }

    /**
     * Duyệt theo con trỏ, nên khoản lỗi hoặc còn chờ ở đầu hàng không chặn các khoản sau. Mỗi trang xử lý song song có
     * giới hạn; xong cả trang mới sang trang sau.
     *
     * @param next (khoản cuối trang trước, cỡ trang) → trang kế
     */
    private <T> int forEach(String work, boolean moneyOut, BiFunction<T, Integer, List<T>> next, Consumer<T> action) {
        var timer = Timer.start(meters);
        int n = 0;
        T after = null;
        List<T> page;
        do {
            page = next.apply(after, props.jobBatchSize());
            if (page.isEmpty()) {
                break;
            }
            if (moneyOut) {
                standby.awaitCopied(); // vùng khác đã lên thay thì có thể đã bán vé cho khoản này: không có xác nhận của nó thì không hoàn
            }
            try (var workers = Executors.newFixedThreadPool(props.jobConcurrency(), Thread.ofVirtual().factory())) {
                for (T item : page) {
                    workers.execute(() -> {
                        try {
                            action.accept(item);
                        } catch (RuntimeException e) {
                            log.warn("{} will be retried: {}: {}", work, item, e.toString());
                        }
                    });
                }
            }
            after = page.getLast();
            n += page.size();
        } while (page.size() == props.jobBatchSize());
        if (n > 0) {
            timer.stop(meters.timer("ticketing.payment.job", "status", work));
        }
        return n;
    }

    private void count(String outcome) {
        meters.counter("ticketing.payments", "outcome", outcome).increment();
    }
}
