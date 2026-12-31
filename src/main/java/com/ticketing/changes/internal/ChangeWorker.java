package com.ticketing.changes.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.changes.internal.ChangeRepository.Change;
import com.ticketing.changes.internal.ChangeRepository.Kind;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.order.OrderApi;
import com.ticketing.order.OrderApi.SoldOrder;
import com.ticketing.payment.PaymentApi;
import com.ticketing.resale.ResaleApi;
import com.ticketing.shared.LocalTimes;
import com.ticketing.ticketing.TicketingApi;
import com.ticketing.waitingroom.WaitingRoomApi;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Phần việc theo từng đơn, từng vé sau khi suất diễn huỷ hoặc dời (ADR-0026). Không có danh sách việc: đơn nào còn sống là việc chưa làm, nên app chết lúc nào
 * thì lần sau cứ quét lại từ đầu. Hai instance cùng chạy thì chờ nhau ở dòng tiền, và người sau không còn gì để hoàn.
 */
@Component
class ChangeWorker {

    private static final Logger log = LoggerFactory.getLogger(ChangeWorker.class);
    /** Số đơn đọc lên mỗi lần quét bảng đơn. */
    private static final int SCAN = 20_000;
    private static final Duration RESTOCK_AFTER = Duration.ofSeconds(10);

    private final ChangeRepository repo;
    private final TicketReturnService returns;
    private final CatalogApi catalog;
    private final OrderApi orders;
    private final PaymentApi payments;
    private final TicketingApi tickets;
    private final ResaleApi resale;
    private final WaitingRoomApi waitingRooms;
    private final Notifications notifications;
    private final ChangesProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;
    /** Mỗi lần xem là một lần quét cả bảng đơn, nên việc chỉ còn chờ thời gian thì không xem lại mỗi vòng. */
    private final Map<Long, Instant> restingUntil = new ConcurrentHashMap<>();

    ChangeWorker(ChangeRepository repo, TicketReturnService returns, CatalogApi catalog, OrderApi orders, PaymentApi payments, TicketingApi tickets,
            ResaleApi resale, WaitingRoomApi waitingRooms, Notifications notifications, ChangesProperties props, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.returns = returns;
        this.catalog = catalog;
        this.orders = orders;
        this.payments = payments;
        this.tickets = tickets;
        this.resale = resale;
        this.waitingRooms = waitingRooms;
        this.notifications = notifications;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${ticketing.changes.interval}")
    void scheduled() {
        for (Change c : repo.open()) {
            if (clock.instant().isBefore(restingUntil.getOrDefault(c.id(), Instant.EPOCH))) {
                continue;
            }
            try {
                if (run(c)) {
                    restingUntil.remove(c.id());
                } else {
                    // Dời: vòng thứ hai chỉ để nhặt những gì đọc giờ cũ. Huỷ: còn chờ cả những đơn đang trả tiền
                    restingUntil.put(c.id(), c.kind() == Kind.RESCHEDULED ? c.createdAt().plus(props.settleAfter()) : clock.instant().plus(props.recheck()));
                }
            } catch (RuntimeException e) {
                log.error("{} of performance {} will be continued: {}", c.kind(), c.performanceId(), e.toString());
            }
        }
        returns.restockLeftovers(clock.instant().minus(RESTOCK_AFTER), props.batchSize());
    }

    /** Làm mọi việc đang có. @return true nếu thay đổi này đã xong hẳn */
    boolean run(Change c) {
        boolean settled = clock.instant().isAfter(c.createdAt().plus(props.settleAfter())); // trước khi quét, không phải sau
        PerformanceInfo show = catalog.performanceInfo(c.performanceId()).orElseThrow();
        boolean clean;
        if (c.kind() == Kind.CANCELLED) {
            clean = drain(c, show) && settled;
        } else if (show.cancelled() || !show.startsAt().equals(c.newStartsAt())) {
            clean = true; // có thay đổi khác đè lên: đừng báo giờ diễn không còn đúng
        } else {
            announce(c, show);
            clean = settled;
        }
        if (clean) {
            repo.done(c.id(), clock.instant());
            log.info("{} of performance {} is complete", c.kind(), c.performanceId());
        }
        return clean;
    }

    // ---------- huỷ ----------

    private boolean drain(Change c, PerformanceInfo show) {
        long performanceId = c.performanceId();
        boolean roomClosed = closeWaitingRoom(performanceId);
        orders.cancelUnpaid(performanceId);
        boolean failed = false;
        List<SoldOrder> sold;
        do {
            sold = orders.sold(performanceId, SCAN);
            int refunded = 0;
            for (int i = 0; i < sold.size(); i += props.batchSize()) {
                refunded += refund(sold.subList(i, Math.min(sold.size(), i + props.batchSize())), c, show);
            }
            failed = refunded < sold.size();
        } while (sold.size() == SCAN && !failed);
        boolean marketClosed = resale.showCancelled(performanceId, c.reason());
        // Vé vừa đổi chủ đúng lúc đơn gốc được hoàn thì câu thu hồi theo đơn không thấy
        int late = tickets.revokeAll(performanceId);
        tellAll(tickets.revokedGiftHolders(performanceId), "cancelled-gift:" + performanceId, "Suất diễn bị huỷ: " + show.eventName(),
                "%s, %s, tại %s không diễn ra: %s. Vé bạn được tặng không còn hiệu lực. Tiền vé được hoàn cho người đã mua."
                        .formatted(show.eventName(), LocalTimes.format(show.startsAt()), show.venueName(), c.reason()));
        return !failed && sold.isEmpty() && late == 0 && marketClosed && roomClosed && !orders.hasOpenOrders(performanceId);
    }

    /** Service queue đang chết thì vòng sau thử lại; không vì nó mà chậm hoàn tiền. */
    private boolean closeWaitingRoom(long performanceId) {
        try {
            waitingRooms.close(performanceId);
            return true;
        } catch (RuntimeException e) {
            log.warn("The waiting room of cancelled performance {} will be closed later: {}", performanceId, e.toString());
            return false;
        }
    }

    /** @return số đơn đã hoàn */
    private int refund(List<SoldOrder> batch, Change c, PerformanceInfo show) {
        try {
            tx.executeWithoutResult(status -> {
                var ids = batch.stream().map(SoldOrder::orderId).toList();
                payments.refundRest(batch.stream().collect(Collectors.toMap(SoldOrder::orderId, SoldOrder::userId)), "performance-cancelled");
                orders.refunded(ids);
                tickets.revokeOrders(ids);
                notifications.enqueue(batch.stream().map(o -> cancelledNotice(o, c, show)).toList());
            });
            meters.counter("ticketing.changes", "outcome", "order-refunded").increment(batch.size());
            return batch.size();
        } catch (RuntimeException e) {
            if (batch.size() == 1) {
                log.error("Cannot refund order {}", batch.getFirst().orderId(), e);
                return 0;
            }
            return batch.stream().mapToInt(o -> refund(List.of(o), c, show)).sum(); // một đơn hỏng không được giữ tiền của 499 đơn kia
        }
    }

    private Message cancelledNotice(SoldOrder o, Change c, PerformanceInfo show) {
        return new Message(o.userId(), Priority.BULK, "cancelled:" + o.orderId(), "Suất diễn bị huỷ: " + show.eventName(),
                "%s, %s, tại %s không diễn ra: %s. Vé không còn hiệu lực. Khoản %,d %s của đơn %s đang được hoàn, bạn không cần làm gì."
                        .formatted(show.eventName(), LocalTimes.format(show.startsAt()), show.venueName(), c.reason(), o.amount(), o.currency(), o.orderId()),
                clock.instant(), null);
    }

    // ---------- dời ----------

    private void announce(Change c, PerformanceInfo show) {
        resale.showMoved(c.performanceId(), show.startsAt());
        var window = repo.window(c.performanceId());
        String body = "%s tại %s chuyển từ %s sang %s: %s. Vé và mã QR của bạn vẫn dùng được.%s".formatted(show.eventName(), show.venueName(),
                LocalTimes.format(c.oldStartsAt()), LocalTimes.format(show.startsAt()), c.reason(),
                window.map(w -> " Nếu không đi được, bạn trả vé và nhận lại tiền trước %s.".formatted(LocalTimes.format(w.closesAt()))).orElse(""));
        tellAll(tickets.holders(c.performanceId()), "moved:" + c.id(), "Suất diễn đổi giờ: " + show.eventName(), body);
    }

    /** Gọi lại được: mỗi người một khoá. */
    private void tellAll(List<Long> users, String key, String subject, String body) {
        for (int i = 0; i < users.size(); i += props.batchSize()) {
            var batch = users.subList(i, Math.min(users.size(), i + props.batchSize()));
            Instant now = clock.instant();
            tx.executeWithoutResult(status -> notifications.enqueue(batch.stream().map(user -> new Message(user, Priority.BULK, key + ":" + user,
                    subject, body, now, null)).toList()));
        }
    }
}
