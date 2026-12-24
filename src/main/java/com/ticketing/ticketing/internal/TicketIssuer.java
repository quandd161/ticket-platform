package com.ticketing.ticketing.internal;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.order.OrderApi;
import com.ticketing.order.OrderApi.PaidOrder;
import com.ticketing.region.Standby;
import com.ticketing.shared.Ids;
import com.ticketing.shared.LocalTimes;
import com.ticketing.ticketing.internal.TicketRepository.NewTicket;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * PAID → TICKET_ISSUED (ADR-0018). Vé, trạng thái đơn và email xác nhận nằm chung một transaction. Bảng đơn chính là hàng đợi: app chết lúc nào
 * thì đơn vẫn PAID và được làm lại, không cần message nào.
 */
@Component
class TicketIssuer {

    private static final Logger log = LoggerFactory.getLogger(TicketIssuer.class);

    private final OrderApi orders;
    private final CatalogApi catalog;
    private final Notifications notifications;
    private final TicketRepository repo;
    private final TicketSigner signer;
    private final TicketingProperties props;
    private final TransactionTemplate tx;
    private final Standby standby;
    private final Clock clock;
    private final MeterRegistry meters;
    /** Đơn có dữ liệu sai nên không phát vé được. Bỏ qua để không chặn các đơn khác; khởi động lại thì thử lại. */
    private final Set<UUID> broken = ConcurrentHashMap.newKeySet();

    TicketIssuer(OrderApi orders, CatalogApi catalog, Notifications notifications, TicketRepository repo, TicketSigner signer,
            TicketingProperties props, TransactionTemplate tx, Standby standby, Clock clock, MeterRegistry meters) {
        this.orders = orders;
        this.catalog = catalog;
        this.notifications = notifications;
        this.repo = repo;
        this.signer = signer;
        this.props = props;
        this.tx = tx;
        this.standby = standby;
        this.clock = clock;
        this.meters = meters;
        meters.gaugeCollectionSize("ticketing.tickets.broken-orders", List.of(), broken);
    }

    @Scheduled(fixedDelayString = "${ticketing.tickets.issue-interval}")
    void scheduled() {
        if (props.issuing() && standby.isReachable()) {
            issueAll();
        }
    }

    /** @return số đơn vừa có vé */
    int issueAll() {
        int total = 0;
        while (true) {
            List<UUID> waiting = orders.awaitingTickets(props.issueBatchSize(), broken);
            int done = issue(waiting);
            total += done;
            // Không phát được đơn nào: instance khác đang làm, để vòng sau
            if (waiting.size() < props.issueBatchSize() || done == 0) {
                return total;
            }
        }
    }

    private int issue(List<UUID> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        try {
            return tx.execute(status -> issueTogether(ids));
        } catch (DataIntegrityViolationException e) {
            if (ids.size() == 1) {
                broken.add(ids.getFirst());
                log.error("Cannot issue tickets for order {}", ids.getFirst(), e);
                return 1; // đã xử lý xong theo nghĩa là không chặn vòng lặp
            }
            return ids.stream().mapToInt(id -> issue(List.of(id))).sum(); // tìm ra đơn hỏng, các đơn còn lại vẫn có vé
        }
    }

    private int issueTogether(List<UUID> ids) {
        standby.commitWhenCopied(); // khách đã thấy mã QR thì vùng nào lên thay cũng phải có đúng mã đó
        List<PaidOrder> locked = orders.lockPaid(ids);
        if (locked.isEmpty()) {
            return 0;
        }
        Map<Long, Optional<PerformanceInfo>> shows = locked.stream().map(PaidOrder::performanceId).distinct()
                .collect(Collectors.toMap(id -> id, catalog::performanceInfo));
        List<NewTicket> tickets = new ArrayList<>();
        List<Message> messages = new ArrayList<>();
        for (PaidOrder o : locked) {
            int before = tickets.size();
            for (PaidOrder.Item i : o.items()) {
                for (int serial = 1; serial <= i.quantity(); serial++) {
                    UUID id = Ids.uuidV7();
                    String qr = signer.sign(new TicketSigner.Content(id, o.performanceId(), i.priceZoneId(), i.seatId()));
                    tickets.add(new NewTicket(id, o.orderId(), i.orderItemId(), serial, o.userId(), o.performanceId(), i.priceZoneId(), i.seatId(), qr));
                }
            }
            messages.add(confirmation(o, tickets.size() - before, shows.get(o.performanceId())));
        }
        repo.insert(tickets);
        notifications.enqueue(messages);
        orders.ticketsIssued(locked.stream().map(PaidOrder::orderId).toList());
        meters.counter("ticketing.tickets.issued").increment(tickets.size());
        return locked.size();
    }

    /** Email không kèm mã QR: thư bị chuyển tiếp hay lộ thì vé không lộ theo. */
    private Message confirmation(PaidOrder o, int count, Optional<PerformanceInfo> show) {
        String what = show.map(s -> "%s, %s, tại %s".formatted(s.eventName(), LocalTimes.format(s.startsAt()), s.venueName())).orElse("sự kiện của bạn");
        return new Message(o.userId(), Priority.HIGH, "tickets:" + o.orderId(), "Vé của bạn đã sẵn sàng",
                "%d vé cho %s. Mở đơn %s để lấy mã QR vào cửa. Không chia sẻ mã: mỗi mã chỉ vào được một lần.".formatted(count, what, o.orderId()),
                clock.instant(), null);
    }
}
