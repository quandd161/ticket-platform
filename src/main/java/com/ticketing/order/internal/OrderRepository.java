package com.ticketing.order.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.order.internal.Order.Status;

@Repository
class OrderRepository {

    private static final String SELECT = """
            SELECT id, user_id, performance_id, sale_phase_id, hold_id, status, total_amount, currency, idempotency_key,
                   expires_at
            FROM orders WHERE %s""";

    private final JdbcClient jdbc;

    OrderRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(Order o) {
        jdbc.sql("""
                INSERT INTO orders (id, user_id, performance_id, sale_phase_id, hold_id, status, total_amount, currency,
                                    idempotency_key, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(o.id(), o.userId(), o.performanceId(), o.salePhaseId(), o.holdId(), o.status().name(),
                        o.totalAmount(), o.currency(), o.idempotencyKey(), Timestamp.from(o.expiresAt()))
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
                            rs.getObject(5, UUID.class), Status.valueOf(rs.getString(6)), rs.getLong(7), rs.getString(8),
                            rs.getString(9), rs.getTimestamp(10).toInstant(), List.of());
                })
                .optional()
                .map(o -> new Order(o.id(), o.userId(), o.performanceId(), o.salePhaseId(), o.holdId(), o.status(),
                        o.totalAmount(), o.currency(), o.idempotencyKey(), o.expiresAt(), items(o.id())));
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
                UPDATE orders SET status = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = ANY(?)""")
                .params(to.name(), id, names(from)).update() == 1;
    }

    /** CAS chỉ khi đơn chưa hết hạn. */
    boolean transitionBeforeExpiry(UUID id, Collection<Status> from, Status to, Instant now) {
        return jdbc.sql("""
                UPDATE orders SET status = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND status = ANY(?) AND expires_at > ?""")
                .params(to.name(), id, names(from), Timestamp.from(now)).update() == 1;
    }

    /** RESERVED quá hạn → EXPIRED theo lô. SKIP LOCKED → nhiều instance chạy song song an toàn. */
    int expireReserved(Instant now, int limit) {
        return jdbc.sql("""
                UPDATE orders SET status = 'EXPIRED', version = version + 1, updated_at = now()
                WHERE id IN (SELECT id FROM orders WHERE status = 'RESERVED' AND expires_at < ?
                             ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED)""")
                .params(Timestamp.from(now), limit).update();
    }

    List<UUID> overdue(Status status, Instant expiredBefore, int limit) {
        return jdbc.sql("SELECT id FROM orders WHERE status = ? AND expires_at < ? ORDER BY expires_at LIMIT ?")
                .params(status.name(), Timestamp.from(expiredBefore), limit).query(UUID.class).list();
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
