package com.ticketing.order.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.catalog.Price;
import com.ticketing.inventory.HeldTickets;
import com.ticketing.inventory.HoldExpiryGuard;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.order.InventorySteps;
import com.ticketing.order.OrderApi;
import com.ticketing.order.internal.Order.Status;
import com.ticketing.promotion.PromotionApi;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * State machine của đơn. Hold quyết định vé thuộc về ai: đơn chỉ thành PAID khi chuyển được hold ACTIVE → CONVERTED
 * (ADR-0010). Mọi chuyển trạng thái là compare-and-set trên dòng đơn.
 */
@Service
class OrderService implements OrderApi, HoldExpiryGuard {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    /** Gồm cả PAYMENT_FAILED: thông báo "thất bại" và "thành công" có thể đến sai thứ tự. */
    private static final Set<Status> CAN_BE_PAID = Set.of(Status.PAYMENT_PROCESSING, Status.PAYMENT_FAILED);
    /** Không có PAYMENT_PROCESSING: tiền có thể đang về. */
    private static final Set<Status> CAN_BE_CANCELLED = Set.of(Status.RESERVED, Status.PAYMENT_FAILED);

    record CheckoutResult(Order order, boolean replayed) {
    }

    /** Chờ inventory lâu hơn chừng này thì gửi lại lệnh. */
    private static final Duration RESEND_AFTER = Duration.ofSeconds(30);

    private final OrderRepository repo;
    private final InventoryApi inventory;
    private final InventorySteps steps;
    private final CatalogApi catalog;
    private final PromotionApi promotion;
    private final OrderProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    OrderService(OrderRepository repo, InventoryApi inventory, InventorySteps steps, CatalogApi catalog, PromotionApi promotion,
            OrderProperties props, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.inventory = inventory;
        this.steps = steps;
        this.catalog = catalog;
        this.promotion = promotion;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    /**
     * Một hold có tối đa một đơn, nên checkout lại cùng hold luôn trả về đơn cũ, kể cả với Idempotency-Key hoặc voucher khác.
     *
     * @param voucherCode null = không dùng. Voucher bị từ chối thì chưa có đơn nào, checkout lại được với mã khác hoặc không mã
     */
    CheckoutResult checkout(UUID holdId, long userId, String idempotencyKey, String voucherCode) {
        var existing = findExisting(holdId, userId, idempotencyKey);
        if (existing.isPresent()) {
            return new CheckoutResult(existing.get(), true);
        }
        if (voucherCode != null) {
            promotion.check(voucherCode); // trước khi gắn hold với đơn, vì sau đó user không tự huỷ hold được nữa
        }
        try {
            // Ngoài transaction: inventory có thể ở service khác. Chết sau bước này thì checkout lại nhận cùng id đơn.
            HeldTickets tickets = inventory.beginCheckout(holdId, userId, Ids.uuidV7());
            requireNotCancelled(tickets.performanceId());
            Order full = price(tickets, userId, idempotencyKey);
            var discount = voucherCode == null ? null : promotion.quote(voucherCode, full.performanceId(), full.totalAmount());
            Order order = discount == null ? full : full.discounted(discount.amount());
            tx.executeWithoutResult(status -> {
                repo.insert(order);
                if (discount != null) {
                    promotion.redeem(discount, order.id(), userId);
                }
            });
            count("reserved");
            return new CheckoutResult(order, false);
        } catch (DuplicateKeyException e) {
            // Hai checkout song song: bản thua trả về đơn của bản thắng.
            return new CheckoutResult(findExisting(holdId, userId, idempotencyKey).orElseThrow(() -> e), true);
        }
    }

    private void requireNotCancelled(long performanceId) {
        if (catalog.performanceInfo(performanceId).filter(PerformanceInfo::cancelled).isPresent()) {
            throw new BusinessException(HttpStatus.CONFLICT, "performance-cancelled", "This performance was cancelled");
        }
    }

    private Optional<Order> findExisting(UUID holdId, long userId, String idempotencyKey) {
        var byHold = repo.findByHold(holdId).filter(o -> o.userId() == userId);
        if (byHold.isEmpty() && repo.findByIdempotencyKey(userId, idempotencyKey).isPresent()) {
            throw new BusinessException(HttpStatus.CONFLICT, "idempotency-key-reused",
                    "This Idempotency-Key was already used to check out another hold");
        }
        return byHold;
    }

    private Order price(HeldTickets tickets, long userId, String idempotencyKey) {
        var prices = catalog.prices(tickets.items().stream().map(HeldTickets.Item::priceZoneId).distinct().toList(), tickets.heldAt());
        List<Order.Item> items = new ArrayList<>();
        long total = 0;
        String currency = null;
        for (HeldTickets.Item i : tickets.items()) {
            Price price = prices.get(i.priceZoneId());
            if (price == null || (currency != null && !currency.equals(price.currency()))) {
                throw new IllegalStateException("No usable price for price_zone " + i.priceZoneId());
            }
            currency = price.currency();
            total = Math.addExact(total, Math.multiplyExact(price.amount(), i.quantity()));
            items.add(new Order.Item(i.seatId(), i.gaInventoryId(), i.priceZoneId(), price.amount(), i.quantity()));
        }
        return new Order(tickets.orderId(), userId, tickets.performanceId(), tickets.salePhaseId(), tickets.holdId(),
                Status.RESERVED, total, 0, currency, idempotencyKey, tickets.heldAt(), tickets.expiresAt(), items);
    }

    Order get(UUID orderId, long userId) {
        return repo.find(orderId).filter(o -> o.userId() == userId)
                .orElseThrow(() -> BusinessException.notFound("order", orderId));
    }

    /** Huỷ đơn chưa trả tiền và trả vé về kho. Idempotent. */
    Order cancel(UUID orderId, long userId) {
        Order order = get(orderId, userId);
        tx.executeWithoutResult(status -> {
            if (repo.transition(orderId, CAN_BE_CANCELLED, Status.CANCELLED)) {
                steps.releaseWithOrder(order.holdId());
                promotion.release(List.of(orderId));
                count("cancelled");
            }
        });
        Order now = get(orderId, userId);
        if (now.status() == Status.PAYMENT_PROCESSING || now.status() == Status.CONFIRMING) {
            throw new BusinessException(HttpStatus.CONFLICT, "payment-in-progress",
                    "The order cannot be cancelled while a payment is in progress");
        }
        if (now.status() != Status.CANCELLED) {
            throw new BusinessException(HttpStatus.CONFLICT, "order-not-cancellable", "The order is " + now.status());
        }
        // Sau khi đơn đã CANCELLED. Chết ở giữa: gọi lại sẽ trả vé, không thì sweeper trả khi hold hết hạn.
        steps.releaseAfterOrder(order.holdId());
        return now;
    }

    @Override
    public PayableOrder startPayment(UUID orderId, long userId) {
        requireNotCancelled(get(orderId, userId).performanceId());
        boolean started = repo.transitionBeforeExpiry(orderId, CAN_BE_CANCELLED, Status.PAYMENT_PROCESSING, clock.instant());
        Order order = get(orderId, userId);
        if (!started && order.status() != Status.PAYMENT_PROCESSING) {
            boolean expired = order.status() == Status.EXPIRED || CAN_BE_CANCELLED.contains(order.status());
            throw expired
                    ? new BusinessException(HttpStatus.GONE, "order-expired", "The order has expired")
                    : new BusinessException(HttpStatus.CONFLICT, "order-not-payable", "The order is " + order.status());
        }
        return new PayableOrder(orderId, order.totalAmount(), order.currency(), order.expiresAt());
    }

    @Override
    public PaymentOutcome paymentSucceeded(UUID orderId) {
        Order order = repo.find(orderId).orElseThrow(() -> BusinessException.notFound("order", orderId));
        PaymentOutcome outcome = tx.execute(status -> {
            if (!repo.transition(orderId, CAN_BE_PAID, Status.CONFIRMING)) {
                return null;
            }
            // Vé đã bị thu hồi thì sửa lại đơn trong cùng transaction thay vì rollback, vì bên gọi có thể đang có transaction.
            return switch (steps.confirmSale(orderId, order.holdId())) {
                case SOLD -> decide(orderId, true);
                case GONE -> decide(orderId, false);
                case LATER -> PaymentOutcome.CONFIRMING;
            };
        });
        return outcome != null ? outcome : outcomeOf(orderId);
    }

    @Override
    public PaymentOutcome saleDecided(UUID orderId, boolean sold) {
        return tx.execute(status -> decide(orderId, sold));
    }

    /** CAS từ CONFIRMING, nên nhận câu trả lời trùng thì không đổi gì. */
    private PaymentOutcome decide(UUID orderId, boolean sold) {
        if (!repo.transition(orderId, Set.of(Status.CONFIRMING), sold ? Status.PAID : Status.EXPIRED)) {
            return outcomeOf(orderId);
        }
        if (!sold) {
            promotion.release(List.of(orderId));
            return tooLate(orderId);
        }
        count("paid");
        return PaymentOutcome.PAID;
    }

    private PaymentOutcome outcomeOf(UUID orderId) {
        return switch (repo.find(orderId).orElseThrow(() -> BusinessException.notFound("order", orderId)).status()) {
            case PAID, TICKET_ISSUED -> PaymentOutcome.PAID;
            case CONFIRMING -> PaymentOutcome.CONFIRMING;
            case EXPIRED, CANCELLED, REFUNDED -> tooLate(orderId);
            case PENDING, RESERVED, PAYMENT_PROCESSING, PAYMENT_FAILED ->
                throw new BusinessException(HttpStatus.CONFLICT, "payment-not-started", "No payment was started for this order");
        };
    }

    private PaymentOutcome tooLate(UUID orderId) {
        log.warn("Payment for order {} arrived after its tickets were given back", orderId);
        count("paid-too-late");
        return PaymentOutcome.TOO_LATE;
    }

    @Override
    public void paymentFailed(UUID orderId) {
        if (repo.transition(orderId, Set.of(Status.PAYMENT_PROCESSING), Status.PAYMENT_FAILED)) {
            count("payment-failed");
        }
    }

    @Override
    public Map<Long, Long> demand(long performanceId) {
        return repo.demand(performanceId);
    }

    @Override
    public Price paidPerTicket(long orderItemId) {
        return repo.paidPerTicket(orderItemId);
    }

    @Override
    public long buyerOf(UUID orderId) {
        return repo.find(orderId).orElseThrow(() -> BusinessException.notFound("order", orderId)).userId();
    }

    @Override
    public List<SoldOrder> sold(long performanceId, int limit) {
        return repo.sold(performanceId, limit);
    }

    /** Vé của các đơn này về kho khi hold hết hạn: suất diễn đã huỷ thì không ai chờ chúng. */
    @Override
    public int cancelUnpaid(long performanceId) {
        int total = 0;
        int n;
        do {
            n = tx.execute(status -> {
                List<UUID> cancelled = repo.cancelUnpaid(performanceId, props.sweeperBatchSize());
                promotion.release(cancelled);
                return cancelled.size();
            });
            total += n;
        } while (n == props.sweeperBatchSize());
        return total;
    }

    @Override
    public boolean hasOpenOrders(long performanceId) {
        return repo.hasOpenOrders(performanceId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void refunded(Collection<UUID> orderIds) {
        repo.refunded(orderIds);
        promotion.release(orderIds);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ReturnedPlace> ticketReturned(UUID orderId, long orderItemId, long refunded) {
        return repo.ticketReturned(orderId, orderItemId, refunded);
    }

    @Override
    public List<UUID> awaitingTickets(int limit, Collection<UUID> except) {
        return repo.awaitingTickets(limit, except);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<PaidOrder> lockPaid(Collection<UUID> orderIds) {
        return repo.lockPaid(orderIds);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void ticketsIssued(Collection<UUID> orderIds) {
        repo.ticketsIssued(orderIds);
    }

    // ---------- hết hạn ----------

    @Override
    public Collection<UUID> holdsToKeep(Instant now) {
        return repo.holdsAwaitingPayment(now, now.minus(props.paymentGrace()));
    }

    /** Vé do sweeper của inventory thu hồi theo hạn của hold; ở đây chỉ đổi trạng thái đơn. @return số đơn vừa hết hạn */
    int expireOverdue() {
        Instant now = clock.instant();
        int batch = props.sweeperBatchSize();
        int total = 0;
        int n;
        do {
            n = tx.execute(status -> {
                List<UUID> expired = repo.expireReserved(now, batch);
                promotion.release(expired);
                return expired.size();
            });
            total += n;
        } while (n == batch);
        List<UUID> unpaid = new ArrayList<>(repo.overdue(Status.PAYMENT_FAILED, now, batch));
        unpaid.addAll(repo.overdue(Status.PAYMENT_PROCESSING, now.minus(props.paymentGrace()), batch));
        for (UUID id : unpaid) {
            total += expireUnpaid(id) ? 1 : 0;
        }
        if (total > 0) {
            meters.counter("ticketing.orders", "outcome", "expired").increment(total);
        }
        return total;
    }

    private boolean expireUnpaid(UUID orderId) {
        UUID holdId = repo.find(orderId).orElseThrow().holdId();
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!repo.transition(orderId, CAN_BE_PAID, Status.EXPIRED)) {
                return false;
            }
            // v3: Redis đã CONVERTED nhưng transaction ghi PAID bị hỏng. Vé đã bán và tiền đã về → hoàn tất đơn.
            // Kiểm tra sau CAS: đang giữ lock dòng đơn nên không có paymentSucceeded nào chạy dở.
            if (steps.soldWithoutOrder(holdId)) {
                log.warn("Order {} was sold but not marked PAID; completing it", orderId);
                repo.transition(orderId, Set.of(Status.EXPIRED), Status.PAID);
                return false;
            }
            promotion.release(List.of(orderId));
            return true;
        }));
    }

    /** Đối soát: lệnh hoặc câu trả lời bị mất thì gửi lại; inventory trả lời giống lần trước. @return số lệnh gửi lại */
    int resendUnanswered() {
        List<UUID> stuck = repo.waitingForInventory(clock.instant().minus(RESEND_AFTER), props.sweeperBatchSize());
        for (UUID id : stuck) {
            tx.executeWithoutResult(status -> {
                // Chạm vào dòng đơn: lần sau chỉ gửi lại nếu vẫn chưa có trả lời sau RESEND_AFTER nữa.
                if (repo.transition(id, Set.of(Status.CONFIRMING), Status.CONFIRMING)) {
                    steps.confirmSale(id, repo.find(id).orElseThrow().holdId());
                    count("confirmation-resent");
                }
            });
        }
        return stuck.size();
    }

    private void count(String outcome) {
        meters.counter("ticketing.orders", "outcome", outcome).increment();
    }
}
