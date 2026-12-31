package com.ticketing.resale.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.notification.TicketSource;
import com.ticketing.order.OrderApi;
import com.ticketing.order.OrderApi.PayableOrder;
import com.ticketing.order.OrderApi.PaymentOutcome;
import com.ticketing.payment.PaymentTarget;
import com.ticketing.resale.internal.ResaleRepository.Listing;
import com.ticketing.resale.internal.ResaleRepository.Payout;
import com.ticketing.resale.internal.ResaleRepository.ResaleOrder;
import com.ticketing.resale.internal.ResaleRepository.Status;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;
import com.ticketing.shared.LocalTimes;
import com.ticketing.ticketing.TicketingApi;
import com.ticketing.ticketing.TicketingApi.OwnedTicket;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Bán lại vé (ADR-0022). Vé chỉ đổi chủ ở một chỗ, {@link #paymentSucceeded}: đơn, vé cũ, vé mới, tin đăng và khoản phải trả người bán nằm chung
 * một transaction. Trước đó người bán vẫn giữ vé và vẫn vào cửa được. Thứ tự khoá: đơn → quota → vé → tin đăng.
 */
@Service
class ResaleService implements PaymentTarget, TicketSource {

    private static final Set<Status> OPEN = Set.of(Status.RESERVED, Status.PAYING);

    record Reserved(ResaleOrder order, boolean replayed) {
    }

    /** Tin đăng của một vé không còn dùng được: phải huỷ tin, ngoài transaction đang bị rollback. */
    private static final class DeadListing extends RuntimeException {

        final UUID listingId;

        DeadListing(UUID listingId) {
            super(null, null, false, false);
            this.listingId = listingId;
        }
    }

    private final ResaleRepository repo;
    private final TicketingApi tickets;
    private final OrderApi orders;
    private final CatalogApi catalog;
    private final Notifications notifications;
    private final ResaleProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    ResaleService(ResaleRepository repo, TicketingApi tickets, OrderApi orders, CatalogApi catalog, Notifications notifications, ResaleProperties props,
            TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.tickets = tickets;
        this.orders = orders;
        this.catalog = catalog;
        this.notifications = notifications;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    // ---------- người bán ----------

    /** Đăng lại cùng vé với cùng giá thì nhận lại tin cũ. */
    Listing list(UUID ticketId, long sellerId, long price) {
        OwnedTicket ticket = tickets.owned(ticketId, sellerId).orElseThrow(() -> BusinessException.notFound("ticket", ticketId));
        if (!ticket.usable()) {
            throw conflict("ticket-not-usable", "This ticket was used, revoked or already sold");
        }
        if (ticket.giftFrom() != null) {
            throw conflict("gifted-ticket", "A ticket you received cannot be sold, only the person who paid for it can");
        }
        PerformanceInfo show = show(ticket.performanceId());
        requireNotCancelled(show);
        Instant closesAt = show.startsAt().minus(props.closesBefore());
        if (!clock.instant().isBefore(closesAt)) {
            throw conflict("resale-closed", "Resale for this performance closed at " + closesAt);
        }
        var paid = orders.paidPerTicket(ticket.orderItemId());
        // Vé mua lại thì trần là giá người này đã trả, không phải giá gốc: qua bao nhiêu tay giá cũng không tăng.
        long cap = repo.purchaseOf(ticket.paidAs()).map(ResaleOrder::price).orElse(paid.amount());
        if (price <= 0 || price > cap) {
            throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "price-not-allowed", "The price must be between 1 and " + cap + ", what you paid",
                    Map.of("maxPrice", cap));
        }
        var listing = new Listing(Ids.uuidV7(), ticketId, sellerId, ticket.performanceId(), ticket.priceZoneId(), ticket.seatId(), price, paid.currency(),
                "ACTIVE", closesAt);
        try {
            repo.insert(listing);
            count("listed");
            return listing;
        } catch (DuplicateKeyException e) {
            return repo.listingOfTicket(ticketId).filter(l -> l.price() == price && l.sellerId() == sellerId)
                    .orElseThrow(() -> conflict("already-listed", "This ticket is already listed, withdraw that listing to change the price"));
        }
    }

    /** Idempotent. Có người đang mua thì không rút được: họ có thể đang trả tiền. */
    void withdraw(UUID listingId, long sellerId) {
        repo.listing(listingId).filter(l -> l.sellerId() == sellerId).orElseThrow(() -> BusinessException.notFound("listing", listingId));
        if (!repo.moveListing(listingId, "ACTIVE", "CANCELLED")) {
            String status = repo.listing(listingId).orElseThrow().status();
            if (!status.equals("CANCELLED")) {
                throw conflict("listing-" + status.toLowerCase(), "The listing is " + status);
            }
        }
    }

    // ---------- người mua ----------

    /** Giữ đúng tin này. */
    Reserved reserve(UUID listingId, long buyerId, String key) {
        // Đọc trước, ngoài transaction: khi nhiều người tranh một vé, người thua không phải ghi gì.
        // Đọc tin đăng rồi mới tìm theo key: đảo lại thì bản gửi trùng có thể thấy tin đã bị giữ mà không biết chính nó đã giữ.
        Listing seen = repo.listing(listingId).orElseThrow(() -> BusinessException.notFound("listing", listingId));
        var replay = repo.orderByKey(buyerId, key);
        if (replay.isPresent()) {
            return replayed(replay.get(), listingId);
        }
        if (seen.sellerId() == buyerId) {
            throw conflict("own-listing", "You cannot buy your own ticket");
        }
        if (!seen.status().equals("ACTIVE")) {
            throw taken();
        }
        try {
            var result = attempt(seen.performanceId(), buyerId, key, () -> repo.reserve(listingId, clock.instant())).orElseThrow(ResaleService::taken);
            return result.replayed() ? replayed(result.order(), listingId) : result;
        } catch (DeadListing e) {
            cancelDead(e);
            throw taken();
        }
    }

    private static Reserved replayed(ResaleOrder order, UUID listingId) {
        if (!order.listingId().equals(listingId)) {
            throw conflict("idempotency-key-reused", "This Idempotency-Key was used for another listing");
        }
        return new Reserved(order, true);
    }

    /** Giữ vé rẻ nhất của khu giá, không quá {@code maxPrice}. */
    Reserved reserveCheapest(long performanceId, long priceZoneId, long maxPrice, long buyerId, String key) {
        while (true) {
            var replay = repo.orderByKey(buyerId, key);
            if (replay.isPresent()) {
                return new Reserved(replay.get(), true);
            }
            try {
                return attempt(performanceId, buyerId, key, () -> repo.reserveCheapest(performanceId, priceZoneId, maxPrice, buyerId, clock.instant()))
                        .orElseThrow(() -> conflict("no-listing", "No ticket is for sale at or below this price"));
            } catch (DeadListing e) {
                cancelDead(e); // mỗi vòng bớt một tin, nên vòng lặp luôn dừng
            }
        }
    }

    /** @return rỗng nếu {@code pick} không lấy được tin nào */
    private Optional<Reserved> attempt(long performanceId, long buyerId, String key, Supplier<Optional<Listing>> pick) {
        return tx.execute(status -> {
            boolean allowed = repo.takeQuota(buyerId, performanceId, props.maxPerBuyer());
            // Dòng quota đang bị khoá, nên bản trùng của chính request này hoặc đã commit và thấy được ở đây, hoặc phải chờ
            var replay = repo.orderByKey(buyerId, key);
            if (replay.isPresent()) {
                status.setRollbackOnly();
                return Optional.of(new Reserved(replay.get(), true));
            }
            if (!allowed) {
                throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "limit-exceeded",
                        "Limit is " + props.maxPerBuyer() + " resale tickets per user for this performance");
            }
            var listing = pick.get();
            if (listing.isEmpty()) {
                status.setRollbackOnly();
                return Optional.empty();
            }
            Listing l = listing.get();
            if (tickets.owned(l.ticketId(), l.sellerId()).filter(OwnedTicket::usable).isEmpty()) {
                throw new DeadListing(l.id());
            }
            Instant ttl = clock.instant().plus(props.reserveTtl());
            var order = new ResaleOrder(Ids.uuidV7(), l.id(), buyerId, performanceId, l.price(), l.currency(), Status.RESERVED,
                    ttl.isBefore(l.closesAt()) ? ttl : l.closesAt(), null);
            repo.insert(order, key);
            count("reserved");
            return Optional.of(new Reserved(order, false));
        });
    }

    /** Vé đã vào cửa hoặc bị thu hồi trong lúc đang đăng bán. */
    private void cancelDead(DeadListing e) {
        repo.moveListing(e.listingId, "ACTIVE", "CANCELLED");
        count("dead-listing");
    }

    ResaleOrder get(UUID orderId, long buyerId) {
        return repo.order(orderId).filter(o -> o.buyerId() == buyerId).orElseThrow(() -> BusinessException.notFound("resale order", orderId));
    }

    /** Idempotent. */
    ResaleOrder cancel(UUID orderId, long buyerId) {
        get(orderId, buyerId);
        tx.executeWithoutResult(status -> close(orderId, Set.of(Status.RESERVED), Status.CANCELLED));
        var order = get(orderId, buyerId);
        if (order.status() == Status.PAYING) {
            throw conflict("payment-in-progress", "A payment is open for this order, wait for its result");
        }
        if (order.status() == Status.PAID || order.status() == Status.REFUNDED) {
            throw conflict("order-not-cancellable", "The order is " + order.status());
        }
        return order;
    }

    /** Trả tin về chợ. */
    boolean close(UUID orderId, Set<Status> from, Status to) {
        if (!repo.moveOrder(orderId, from, to)) {
            return false;
        }
        ResaleOrder order = repo.order(orderId).orElseThrow();
        repo.returnQuota(order.buyerId(), order.performanceId());
        repo.moveListing(order.listingId(), "RESERVED", "ACTIVE");
        return true;
    }

    /** @return số đơn vừa hết hạn */
    int expireOverdue() {
        Instant now = clock.instant();
        return expire(Status.RESERVED, now) + expire(Status.PAYING, now.minus(props.paymentGrace()));
    }

    private int expire(Status status, Instant expiredBefore) {
        int n = 0;
        for (UUID id : repo.overdue(status, expiredBefore, props.jobBatchSize())) {
            if (Boolean.TRUE.equals(tx.execute(s -> close(id, Set.of(status), Status.EXPIRED)))) {
                n++;
            }
        }
        return n;
    }

    // ---------- tiền về (module payment gọi) ----------

    @Override
    public Kind kind() {
        return Kind.RESALE;
    }

    @Override
    public PayableOrder startPayment(UUID orderId, long userId) {
        requireNotCancelled(show(get(orderId, userId).performanceId()));
        boolean started = repo.startPaying(orderId, clock.instant());
        ResaleOrder order = get(orderId, userId);
        if (!started && order.status() != Status.PAYING) {
            throw order.status() == Status.EXPIRED || order.status() == Status.RESERVED
                    ? new BusinessException(HttpStatus.GONE, "order-expired", "The order has expired")
                    : conflict("order-not-payable", "The order is " + order.status());
        }
        return new PayableOrder(orderId, order.price(), order.currency(), order.expiresAt());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentOutcome paymentSucceeded(UUID orderId) {
        ResaleOrder order = repo.lockOrder(orderId).orElseThrow(() -> BusinessException.notFound("resale order", orderId));
        if (order.status() == Status.PAID) {
            return PaymentOutcome.PAID;
        }
        // Xét cả giờ chứ không chỉ trạng thái: job dọn đơn có đứng thì cũng không vé nào đổi chủ sau khi máy quét đã tải danh sách vé chết.
        Instant now = clock.instant();
        if (!OPEN.contains(order.status()) || now.isAfter(order.expiresAt().plus(props.paymentGrace()))) {
            return PaymentOutcome.TOO_LATE;
        }
        Listing listing = repo.listing(order.listingId()).orElseThrow();
        var newTicket = tickets.reissue(listing.ticketId(), listing.sellerId(), order.buyerId());
        if (newTicket.isEmpty()) { // người bán đã dùng vé để vào cửa, hoặc vé bị thu hồi
            repo.moveOrder(orderId, OPEN, Status.CANCELLED);
            repo.returnQuota(order.buyerId(), order.performanceId());
            repo.moveListing(listing.id(), "RESERVED", "CANCELLED");
            count("ticket-gone");
            return PaymentOutcome.TOO_LATE;
        }
        repo.paid(orderId, newTicket.get());
        repo.moveListing(listing.id(), "RESERVED", "SOLD");
        PerformanceInfo show = show(listing.performanceId());
        long amount = order.price() - Math.multiplyExact(order.price(), (long) props.feePercent()) / 100;
        repo.insert(new Payout(orderId, listing.sellerId(), amount, order.currency(), "PENDING", show.startsAt().plus(props.payoutDelay())));
        notifications.enqueue(List.of(
                new Message(order.buyerId(), Priority.HIGH, "resale-bought:" + orderId, "Vé của bạn đã sẵn sàng",
                        "Bạn đã mua lại một vé %s, %s, tại %s. Mã vé: %s. Không chia sẻ mã QR: mỗi mã chỉ vào được một lần."
                                .formatted(show.eventName(), LocalTimes.format(show.startsAt()), show.venueName(), newTicket.get()), now, null),
                new Message(listing.sellerId(), Priority.HIGH, "resale-sold:" + orderId, "Đã bán được vé " + show.eventName(),
                        "Vé của bạn đã có người mua, mã QR cũ không còn dùng được. Bạn nhận %,d %s sau buổi diễn.".formatted(amount, order.currency()), now, null)));
        count("sold");
        return PaymentOutcome.PAID;
    }

    /** Người mua được trả lại cho tới khi đơn hết hạn. */
    @Override
    public void paymentFailed(UUID orderId) {
        repo.moveOrder(orderId, Set.of(Status.PAYING), Status.RESERVED);
    }

    @Override
    public long buyerOf(UUID orderId) {
        return repo.order(orderId).orElseThrow(() -> BusinessException.notFound("resale order", orderId)).buyerId();
    }

    // ----------

    @Override
    public boolean hasTickets(long performanceId) {
        return repo.hasOpenListings(performanceId, clock.instant());
    }

    private PerformanceInfo show(long performanceId) {
        return catalog.performanceInfo(performanceId).orElseThrow();
    }

    private static void requireNotCancelled(PerformanceInfo show) {
        if (show.cancelled()) {
            throw conflict("performance-cancelled", "This performance was cancelled");
        }
    }

    private void count(String outcome) {
        meters.counter("ticketing.resale", "outcome", outcome).increment();
    }

    private static BusinessException taken() {
        return conflict("listing-unavailable", "Someone else is buying this ticket, or it is no longer for sale");
    }

    private static BusinessException conflict(String type, String detail) {
        return new BusinessException(HttpStatus.CONFLICT, type, detail);
    }
}
