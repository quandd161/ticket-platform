package com.ticketing.notification.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.SaleOpeningChanged;
import com.ticketing.campaign.SalePhaseLookup;
import com.ticketing.catalog.CatalogApi;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.notification.TicketSource;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.LocalTimes;

/** Nhắc giờ mở bán và báo có vé trả lại. */
@Service
class ReminderService {

    private static final Logger log = LoggerFactory.getLogger(ReminderService.class);
    /** Tin "có vé" cũ hơn chừng này thì vé gần như chắc chắn đã hết. */
    private static final Duration RESTOCK_NEWS_TTL = Duration.ofMinutes(15);

    private final JdbcClient jdbc;
    private final NotificationQueue queue;
    private final CampaignApi campaign;
    private final SalePhaseLookup phases;
    private final CatalogApi catalog;
    private final InventoryApi inventory;
    private final List<TicketSource> otherSources;
    private final NotificationProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    ReminderService(JdbcClient jdbc, NotificationQueue queue, CampaignApi campaign, SalePhaseLookup phases, CatalogApi catalog, InventoryApi inventory,
            List<TicketSource> otherSources, NotificationProperties props, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.campaign = campaign;
        this.phases = phases;
        this.catalog = catalog;
        this.inventory = inventory;
        this.otherSources = otherSources;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    /** Lời nhắc là một thông báo hẹn giờ, nằm sẵn trong hàng đợi: tới giờ không phải tạo hàng loạt nữa. */
    void remindBeforeOpening(long salePhaseId, long userId) {
        tx.executeWithoutResult(status -> {
            var found = phases.phase(salePhaseId).orElseThrow(() -> BusinessException.notFound("sale phase", salePhaseId));
            Instant opens = found.phase().startsAt();
            if (!opens.isAfter(clock.instant())) {
                throw new BusinessException(HttpStatus.CONFLICT, "sale-already-open", "This sale phase opened at " + opens);
            }
            queue.enqueue(reminders(salePhaseId, found.performanceId(), opens, opens, List.of(userId)));
        });
    }

    /**
     * Đợt bán bị dời thì người đã đặt nhắc được nhắc theo giờ mới, kể cả ai đã nhận thư ghi giờ cũ. Đợt bị xoá thì bỏ lời nhắc. Chạy trong transaction của
     * {@code campaign}. Thư mới mang id mới, nên bản cũ đang gửi dở không làm nó bị coi là gửi trùng.
     */
    @EventListener
    void openingChanged(SaleOpeningChanged e) {
        if (e.opensAt() == null) {
            queue.dropSaleReminders(List.of(e.salePhaseId()));
            return;
        }
        // Mở sớm hơn, có khi mở ngay: vẫn báo trong chừng này, thay vì bỏ thư vì đã quá giờ mở.
        Instant atLeast = clock.instant().plus(props.reminderLead());
        queue.enqueue(reminders(e.salePhaseId(), e.performanceId(), e.opensAt(), e.opensAt().isAfter(atLeast) ? e.opensAt() : atLeast,
                queue.takeSaleReminders(e.salePhaseId())));
    }

    private List<Message> reminders(long salePhaseId, long performanceId, Instant opens, Instant expiresAt, List<Long> users) {
        var show = catalog.performanceInfo(performanceId).orElseThrow();
        return users.stream().map(user -> new Message(user, Priority.BULK, reminderKey(salePhaseId, user), "Sắp mở bán: " + show.eventName(),
                "%s tại %s mở bán lúc %s.".formatted(show.eventName(), show.venueName(), LocalTimes.format(opens)),
                opens.minus(props.reminderLead()), expiresAt)).toList();
    }

    void cancelReminder(long salePhaseId, long userId) {
        queue.cancel(reminderKey(salePhaseId, userId));
    }

    private static String reminderKey(long salePhaseId, long userId) {
        return remindersOf(salePhaseId) + userId;
    }

    static String remindersOf(long salePhaseId) {
        return "sale-opening:" + salePhaseId + ":";
    }

    void watchRestock(long performanceId, long userId) {
        if (catalog.performanceInfo(performanceId).orElseThrow(() -> BusinessException.notFound("performance", performanceId)).cancelled()) {
            throw new BusinessException(HttpStatus.CONFLICT, "performance-cancelled", "This performance was cancelled");
        }
        jdbc.sql("INSERT INTO restock_watch (performance_id, user_id) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(performanceId, userId).update();
    }

    void unwatchRestock(long performanceId, long userId) {
        jdbc.sql("DELETE FROM restock_watch WHERE performance_id = ? AND user_id = ?").params(performanceId, userId).update();
    }

    @Scheduled(initialDelayString = "${ticketing.notification.restock-interval}", fixedDelayString = "${ticketing.notification.restock-interval}")
    void announceRestock() {
        for (long id : jdbc.sql("SELECT performance_id FROM restock_watch GROUP BY performance_id").query(Long.class).list()) {
            try {
                announceRestock(id);
            } catch (RuntimeException e) { // bản tách service: inventory có thể đang chết
                log.warn("Restock check for performance {} failed: {}", id, e.toString());
            }
        }
    }

    /** Báo theo nhóm nhỏ, ai chờ trước được báo trước: vài vé trả lại không đáng để hàng nghìn người cùng quay lại tranh nhau. */
    private void announceRestock(long performanceId) {
        Instant now = clock.instant();
        var show = catalog.performanceInfo(performanceId).orElseThrow();
        if (show.cancelled() || !show.startsAt().isAfter(now)) { // hết đợt bán vẫn chờ được: còn chợ bán lại
            jdbc.sql("DELETE FROM restock_watch WHERE performance_id = ?").param(performanceId).update();
            return;
        }
        boolean onSale = campaign.phases(performanceId).stream().anyMatch(p -> p.isOpenAt(now)) && inventory.hasTicketsLeft(performanceId);
        if (!onSale && otherSources.stream().noneMatch(s -> s.hasTickets(performanceId))) {
            return;
        }
        tx.executeWithoutResult(status -> {
            var users = jdbc.sql("""
                    DELETE FROM restock_watch WHERE performance_id = ? AND user_id = ANY(ARRAY(
                        SELECT user_id FROM restock_watch WHERE performance_id = ? ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED))
                    RETURNING user_id""").params(performanceId, performanceId, props.restockBatch()).query(Long.class).list();
            // Số người mỗi vòng có giới hạn nên gửi ở mức HIGH được: xếp sau một đợt nhắc lớn thì tin tới nơi là vé đã hết.
            queue.enqueue(users.stream().map(user -> new Message(user, Priority.HIGH, "restock:" + performanceId + ":" + user + ":" + now.toEpochMilli(),
                    "Vừa có vé: " + show.eventName(),
                    "%s, %s, vừa có vé trả lại hoặc bán lại. Số lượng ít, không đảm bảo còn khi bạn mở trang.".formatted(show.eventName(), LocalTimes.format(show.startsAt())),
                    now, now.plus(RESTOCK_NEWS_TTL))).toList());
        });
    }
}
