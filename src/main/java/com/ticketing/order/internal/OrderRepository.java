package com.ticketing.order.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.catalog.Price;
import com.ticketing.order.OrderApi.PaidOrder;
import com.ticketing.order.OrderApi.ReturnedPlace;
import com.ticketing.order.OrderApi.SoldOrder;
import com.ticketing.order.internal.Order.Status;

@Repository
class OrderRepository {

    private static final String SELECT = """
            SELECT id, user_id, performance_id, sale_phase_id, hold_id, status, total_amount, currency, idempotency_key,
                   expires_at, discount_amount, held_at
            FROM orders WHERE %s""";

    private final JdbcClient jdbc;

    OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(Order o) {
        jdbc.sql("""
                INSERT INTO orders (id, user_id, performance_id, sale_phase_id, hold_id, status, total_amount, currency,
                                    idempotency_key, expires_at, discount_amount, held_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(o.id(), o.userId(), o.performanceId(), o.salePhaseId(), o.holdId(), o.status().name(),
                        o.totalAmount(), o.currency(), o.idempotencyKey(), Timestamp.from(o.expiresAt()),
                        o.discountAmount(), Timestamp.from(o.heldAt()))
                .update();
        for (Order.Item i : o.items()) {
            jdbc.sql("""
                    INSERT INTO order_item (order_id, seat_id, ga_inventory_id, price_zone_id, unit_price, quantity)
                    VALUES (?, ?, ?, ?, ?, ?)""")
                    .params(o.id(), i.seatId(), i.gaInventoryId(), i.priceZoneId(), i.unitPrice(), i.quantity()).update();
        }
    }

    Optional<Order> find(UUID id) {
        return query("id = ?", id);
    }

    Optional<Order> findByHold(UUID holdId) {
        return query("hold_id = ?", holdId);
    }

    Optional<Order> findByIdempotencyKey(long userId, String key) {
        return query("user_id = ? AND idempotency_key = ?", userId, key);
    }

    private Optional<Order> query(String where, Object... params) {
        return jdbc.sql(SELECT.formatted(where)).params(params)
                .query((rs, i) -> {
                    UUID id = rs.getObject(1, UUID.class);
                    return new Order(id, rs.getLong(2), rs.getLong(3), rs.getObject(4, Long.class),
                            rs.getObject(5, UUID.class), Status.valueOf(rs.getString(6)), rs.getLong(7), rs.getLong(11), rs.getString(8),
                            rs.getString(9), rs.getTimestamp(12) == null ? null : rs.getTimestamp(12).toInstant(), rs.getTimestamp(10).toInstant(), List.of());
                })
                .optional()
                .map(o -> new Order(o.id(), o.userId(), o.performanceId(), o.salePhaseId(), o.holdId(), o.status(),
                        o.totalAmount(), o.discountAmount(), o.currency(), o.idempotencyKey(), o.heldAt(), o.expiresAt(), items(o.id())));
    }

    private List<Order.Item> items(UUID orderId) {
        return jdbc.sql("""
                SELECT seat_id, ga_inventory_id, price_zone_id, unit_price, quantity FROM order_item
                WHERE order_id = ? ORDER BY id""")
                .param(orderId)
                .query((rs, i) -> new Order.Item(rs.getObject(1, Long.class), rs.getObject(2, Long.class),
                        rs.getLong(3), rs.getLong(4), rs.getInt(5))).list();
    }

    /** CAS. @return true nếu chính lời gọi này chuyển trạng thái. */
    boolean transition(UUID id, Collection<Status> from, Status to) {
        return jdbc.sql("""
                UPDATE orders SET status = ?, version = version + 1, updated_at = now(), paid_at = CASE WHEN ? THEN now() ELSE paid_at END
                WHERE id = ? AND status = ANY(?)""")
                .params(to.name(), to == Status.PAID, id, names(from)).update() == 1;
    }

    /** CAS chỉ khi đơn chưa hết hạn. */
    boolean transitionBeforeExpiry(UUID id, Collection<Status> from, Status to, Instant now) {
        return jdbc.sql("""
                UPDATE orders SET status = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = ANY(?) AND expires_at > ?""")
                .params(to.name(), id, names(from), Timestamp.from(now)).update() == 1;
    }

    /** RESERVED quá hạn → EXPIRED theo lô. SKIP LOCKED → nhiều instance chạy song song an toàn. */
    List<UUID> expireReserved(Instant now, int limit) {
        return jdbc.sql("""
                UPDATE orders SET status = 'EXPIRED', version = version + 1, updated_at = now()
                WHERE id IN (SELECT id FROM orders WHERE status = 'RESERVED' AND expires_at < ?
                             ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING id""")
                .params(Timestamp.from(now), limit).query(UUID.class).list();
    }

    List<UUID> overdue(Status status, Instant expiredBefore, int limit) {
        return jdbc.sql("SELECT id FROM orders WHERE status = ? AND expires_at < ? ORDER BY expires_at LIMIT ?")
                .params(status.name(), Timestamp.from(expiredBefore), limit).query(UUID.class).list();
    }

    Price paidPerTicket(long orderItemId) {
        return jdbc.sql("""
                SELECT coalesce(floor(i.unit_price::numeric * o.total_amount / nullif(o.total_amount + o.discount_amount, 0)), 0), o.currency
                FROM order_item i JOIN orders o ON o.id = i.order_id WHERE i.id = ?""")
                .param(orderItemId).query((rs, i) -> new Price(rs.getLong(1), rs.getString(2))).single();
    }

    Map<Long, Long> demand(long performanceId) {
        return jdbc.sql("""
                SELECT i.price_zone_id, sum(i.quantity - i.returned) FROM orders o JOIN order_item i ON i.order_id = o.id
                WHERE o.performance_id = ? AND o.status NOT IN ('EXPIRED', 'CANCELLED', 'REFUNDED') GROUP BY 1""").param(performanceId)
                .query((rs, i) -> Map.entry(rs.getLong(1), rs.getLong(2))).list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    // ---------- huỷ suất diễn, trả vé (ADR-0026). orders không có index theo performance_id: mỗi câu dưới đây quét cả bảng ----------

    List<SoldOrder> sold(long performanceId, int limit) {
        return jdbc.sql("""
                SELECT id, user_id, total_amount - refunded_amount, currency FROM orders
                WHERE performance_id = ? AND status IN ('PAID', 'TICKET_ISSUED') ORDER BY id LIMIT ?""").params(performanceId, limit)
                .query((rs, i) -> new SoldOrder(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getString(4))).list();
    }

    List<UUID> cancelUnpaid(long performanceId, int limit) {
        return jdbc.sql("""
                UPDATE orders SET status = 'CANCELLED', version = version + 1, updated_at = now()
                WHERE id IN (SELECT id FROM orders WHERE performance_id = ? AND status IN ('RESERVED', 'PAYMENT_FAILED') LIMIT ? FOR UPDATE SKIP LOCKED)
                RETURNING id""").params(performanceId, limit).query(UUID.class).list();
    }

    boolean hasOpenOrders(long performanceId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM orders WHERE performance_id = ?
                                                      AND status IN ('RESERVED', 'PAYMENT_PROCESSING', 'PAYMENT_FAILED', 'CONFIRMING'))""")
                .param(performanceId).query(Boolean.class).single();
    }

    void refunded(Collection<UUID> ids) {
        jdbc.sql("""
                UPDATE orders SET status = 'REFUNDED', version = version + 1, updated_at = now()
                WHERE id = ANY(?) AND status IN ('PAID', 'TICKET_ISSUED')""").param(new SqlArrayValue("uuid", ids.toArray())).update();
    }

    Optional<ReturnedPlace> ticketReturned(UUID orderId, long orderItemId, long refunded) {
        if (jdbc.sql("""
                UPDATE orders SET refunded_amount = refunded_amount + ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = 'TICKET_ISSUED'""").params(refunded, orderId).update() == 0) {
            return Optional.empty();
        }
        return jdbc.sql("""
                UPDATE order_item i SET returned = i.returned + 1 FROM orders o WHERE i.id = ? AND i.order_id = ? AND o.id = i.order_id
                RETURNING o.hold_id, i.seat_id, i.ga_inventory_id""").params(orderItemId, orderId)
                .query((rs, i) -> new ReturnedPlace(rs.getObject(1, UUID.class), rs.getObject(2, Long.class), rs.getObject(3, Long.class))).optional();
    }

    // ---------- phát vé ----------

    List<UUID> awaitingTickets(int limit, Collection<UUID> except) {
        return jdbc.sql("SELECT id FROM orders WHERE status = 'PAID' AND id <> ALL(?) ORDER BY expires_at LIMIT ?")
                .params(new SqlArrayValue("uuid", except.toArray()), limit).query(UUID.class).list();
    }

    /** Bỏ qua đơn đang được instance khác phát vé. */
    List<PaidOrder> lockPaid(Collection<UUID> ids) {
        Map<UUID, List<PaidOrder.Item>> items = new HashMap<>();
        var locked = jdbc.sql("SELECT id, user_id, performance_id FROM orders WHERE id = ANY(?) AND status = 'PAID' FOR UPDATE SKIP LOCKED")
                .param(new SqlArrayValue("uuid", ids.toArray()))
                .query((rs, i) -> new PaidOrder(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3),
                        items.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>()))).list();
        jdbc.sql("SELECT order_id, id, seat_id, price_zone_id, quantity FROM order_item WHERE order_id = ANY(?) ORDER BY id")
                .param(new SqlArrayValue("uuid", items.keySet().toArray()))
                .query(rs -> {
                    items.get(rs.getObject(1, UUID.class))
                            .add(new PaidOrder.Item(rs.getLong(2), rs.getObject(3, Long.class), rs.getLong(4), rs.getInt(5)));
                });
        return locked;
    }

    void ticketsIssued(Collection<UUID> ids) {
        jdbc.sql("UPDATE orders SET status = 'TICKET_ISSUED', version = version + 1, updated_at = now() WHERE id = ANY(?) AND status = 'PAID'")
                .param(new SqlArrayValue("uuid", ids.toArray())).update();
    }

    List<UUID> waitingForInventory(Instant since, int limit) {
        return jdbc.sql("SELECT id FROM orders WHERE status = 'CONFIRMING' AND updated_at < ? ORDER BY expires_at LIMIT ?")
                .params(Timestamp.from(since), limit).query(UUID.class).list();
    }

    /** Hold đã quá hạn của các đơn đang chờ tiền về (còn trong ân hạn), hoặc đã có tiền và đang chờ inventory (chờ tới khi có trả lời). */
    List<UUID> holdsAwaitingPayment(Instant now, Instant graceStart) {
        return jdbc.sql("""
                SELECT hold_id FROM orders
                WHERE status = 'PAYMENT_PROCESSING' AND expires_at < ? AND expires_at >= ?
                   OR status = 'CONFIRMING' AND expires_at < ?""")
                .params(Timestamp.from(now), Timestamp.from(graceStart), Timestamp.from(now)).query(UUID.class).list();
    }

    private static SqlArrayValue names(Collection<Status> statuses) {
        return new SqlArrayValue("text", statuses.stream().map(Status::name).toArray());
    }
}
