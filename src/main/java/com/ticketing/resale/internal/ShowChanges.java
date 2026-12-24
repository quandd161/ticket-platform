package com.ticketing.resale.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.payment.PaymentApi;
import com.ticketing.resale.ResaleApi;
import com.ticketing.resale.internal.ResaleRepository.Payout;
import com.ticketing.resale.internal.ResaleRepository.ResaleOrder;
import com.ticketing.resale.internal.ResaleRepository.Status;

/** Phần của chợ bán lại khi suất diễn huỷ, dời, hoặc vé bị trả (ADR-0026). */
@Service
class ShowChanges implements ResaleApi {

    private final ResaleRepository repo;
    private final ResaleService resale;
    private final PaymentApi payments;
    private final CatalogApi catalog;
    private final Notifications notifications;
    private final ResaleProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    ShowChanges(ResaleRepository repo, ResaleService resale, PaymentApi payments, CatalogApi catalog, Notifications notifications, ResaleProperties props,
            TransactionTemplate tx, Clock clock) {
        this.repo = repo;
        this.resale = resale;
        this.payments = payments;
        this.catalog = catalog;
        this.notifications = notifications;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    @Override
    public Optional<Purchase> purchaseOf(UUID ticketId) {
        return repo.purchaseOf(ticketId).map(o -> new Purchase(o.id(), o.price(), o.currency()));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean withdrawListingOf(UUID ticketId) {
        return repo.listingOfTicket(ticketId).map(l -> repo.moveListing(l.id(), "ACTIVE", "CANCELLED")).orElse(true);
    }

    @Override
    public void showMoved(long performanceId, Instant startsAt) {
        repo.moveClosing(performanceId, startsAt.minus(props.closesBefore()));
        repo.movePayoutsDue(performanceId, startsAt.plus(props.payoutDelay()));
    }

    @Override
    public boolean showCancelled(long performanceId, String reason) {
        // Đơn chưa trả tiền trước: huỷ đơn thì tin quay lại chợ, rồi cả chợ đóng một lượt. Đơn đang trả tiền thì chờ có kết quả.
        for (UUID id : repo.ordersOf(performanceId, Status.RESERVED, props.jobBatchSize())) {
            tx.executeWithoutResult(status -> resale.close(id, Set.of(Status.RESERVED), Status.CANCELLED));
        }
        repo.cancelListings(performanceId);
        String show = catalog.performanceInfo(performanceId).orElseThrow().eventName();
        List<UUID> paid;
        do {
            paid = repo.ordersOf(performanceId, Status.PAID, props.jobBatchSize());
            var batch = paid;
            if (!batch.isEmpty()) {
                tx.executeWithoutResult(status -> refund(batch, show, reason));
            }
        } while (paid.size() == props.jobBatchSize());
        return !repo.hasOpenTrade(performanceId);
    }

    /** Payment trước, đơn sau: cùng thứ tự khoá với lúc tiền về. */
    private void refund(List<UUID> ids, String show, String reason) {
        var orders = ids.stream().map(id -> repo.order(id).orElseThrow()).collect(Collectors.toMap(ResaleOrder::id, o -> o));
        payments.refundRest(orders.values().stream().collect(Collectors.toMap(ResaleOrder::id, ResaleOrder::buyerId)), "performance-cancelled");
        var messages = new ArrayList<Message>();
        Instant now = clock.instant();
        for (UUID id : repo.refunded(ids)) {
            messages.add(new Message(orders.get(id).buyerId(), Priority.BULK, "resale-cancelled:" + id, "Suất diễn bị huỷ: " + show,
                    "%s không diễn ra: %s. Tiền vé bạn mua lại ở đơn %s đang được hoàn, bạn không cần làm gì.".formatted(show, reason, id), now, null));
        }
        for (Payout p : repo.cancelPayouts(ids)) {
            messages.add(new Message(p.sellerId(), Priority.BULK, "resale-payout-cancelled:" + p.orderId(), "Suất diễn bị huỷ: " + show,
                    "%s không diễn ra nên khoản %,d %s từ vé bạn bán lại không được chuyển nữa. Bạn được hoàn lại số tiền đã trả cho vé đó."
                            .formatted(show, p.amount(), p.currency()), now, null));
        }
        notifications.enqueue(messages);
    }

    @Override
    public Duration payoutDelay() {
        return props.payoutDelay();
    }
}
