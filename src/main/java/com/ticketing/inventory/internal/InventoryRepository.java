package com.ticketing.inventory.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.inventory.GaAvailability;

@Repository
class InventoryRepository {

    private final JdbcClient jdbc;

    InventoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    long insertGa(long performanceId, long sectionId, long priceZoneId, int total) {
        return jdbc.sql("""
                INSERT INTO ga_inventory (performance_id, section_id, price_zone_id, total, available)
                VALUES (?, ?, ?, ?, ?) RETURNING id""")
                .params(performanceId, sectionId, priceZoneId, total, total)
                .query(Long.class).single();
    }

    void insertSeats(long performanceId, long priceZoneId, long[] seatIds) {
        jdbc.sql("""
                INSERT INTO seat_inventory (performance_id, seat_id, price_zone_id)
                SELECT ?, unnest(?), ?""")
                .param(performanceId)
                .param(new SqlArrayValue("bigint", (Object[]) boxed(seatIds)))
                .param(priceZoneId)
                .update();
    }

    List<GaAvailability> gaAvailability(long performanceId) {
        return jdbc.sql("""
                SELECT id, section_id, price_zone_id, total, available
                FROM ga_inventory WHERE performance_id = ? ORDER BY id""")
                .param(performanceId)
                .query((rs, i) -> new GaAvailability(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                        rs.getInt(4), rs.getInt(5)))
                .list();
    }

    Optional<Long> performanceOfGa(long gaInventoryId) {
        return jdbc.sql("SELECT performance_id FROM ga_inventory WHERE id = ?")
                .param(gaInventoryId).query(Long.class).optional();
    }

    // ---------- hold ----------

    void insertHold(Hold h) {
        jdbc.sql("""
                INSERT INTO hold (id, performance_id, user_id, status, idempotency_key, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .params(h.id(), h.performanceId(), h.userId(), h.status().name(), h.idempotencyKey(),
                        Timestamp.from(h.expiresAt()), Timestamp.from(h.createdAt()))
                .update();
        for (Hold.Item item : h.items()) {
            jdbc.sql("INSERT INTO hold_item (hold_id, seat_id, ga_inventory_id, quantity) VALUES (?, ?, ?, ?)")
                    .params(h.id(), item.seatId(), item.gaInventoryId(), item.quantity())
                    .update();
        }
    }

    Optional<Hold> findHold(UUID id) {
        return jdbc.sql("""
                SELECT id, performance_id, user_id, status, idempotency_key, expires_at, created_at
                FROM hold WHERE id = ?""")
                .param(id)
                .query((rs, i) -> new Hold(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3),
                        Hold.Status.valueOf(rs.getString(4)), rs.getString(5),
                        rs.getTimestamp(6).toInstant(), rs.getTimestamp(7).toInstant(), List.of()))
                .optional()
                .map(h -> h.withItems(findItems(h.id())));
    }

    Optional<UUID> findHoldIdByIdempotencyKey(long userId, String key) {
        return jdbc.sql("SELECT id FROM hold WHERE user_id = ? AND idempotency_key = ?")
                .params(userId, key).query(UUID.class).optional();
    }

    private List<Hold.Item> findItems(UUID holdId) {
        return jdbc.sql("SELECT seat_id, ga_inventory_id, quantity FROM hold_item WHERE hold_id = ? ORDER BY id")
                .param(holdId)
                .query((rs, i) -> new Hold.Item(rs.getObject(1, Long.class), rs.getObject(2, Long.class),
                        rs.getInt(3)))
                .list();
    }

    /** CAS ACTIVE → {@code to}. @return true nếu chính lời gọi này chuyển trạng thái. */
    boolean transitionFromActive(UUID holdId, long userId, Hold.Status to) {
        return jdbc.sql("""
                UPDATE hold SET status = ?, updated_at = now()
                WHERE id = ? AND user_id = ? AND status = 'ACTIVE'""")
                .params(to.name(), holdId, userId)
                .update() == 1;
    }

    /** Chọn và đánh dấu EXPIRED một lô hold quá hạn. SKIP LOCKED → nhiều instance chạy song song an toàn. */
    List<UUID> expireBatch(Instant now, int limit) {
        return jdbc.sql("""
                UPDATE hold SET status = 'EXPIRED', updated_at = now()
                WHERE id IN (SELECT id FROM hold
                             WHERE status = 'ACTIVE' AND expires_at < ?
                             ORDER BY expires_at LIMIT ?
                             FOR UPDATE SKIP LOCKED)
                RETURNING id""")
                .params(Timestamp.from(now), limit)
                .query(UUID.class).list();
    }

    /** Trả kho cho các hold đã kết thúc (EXPIRED/RELEASED). Tăng nguyên tử, không read-modify-write. */
    void returnStock(List<UUID> holdIds) {
        SqlArrayValue ids = new SqlArrayValue("uuid", holdIds.toArray());
        jdbc.sql("""
                UPDATE ga_inventory g SET available = g.available + s.qty, version = g.version + 1
                FROM (SELECT ga_inventory_id, sum(quantity)::int AS qty FROM hold_item
                      WHERE hold_id = ANY(?) AND ga_inventory_id IS NOT NULL
                      GROUP BY ga_inventory_id ORDER BY ga_inventory_id) s
                WHERE g.id = s.ga_inventory_id""")
                .param(ids).update();
        jdbc.sql("""
                UPDATE seat_inventory SET status = 'AVAILABLE', hold_id = NULL, version = version + 1, updated_at = now()
                WHERE hold_id = ANY(?) AND status = 'HELD'""")
                .param(ids).update();
    }

    private static Long[] boxed(long[] values) {
        Long[] out = new Long[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = values[i];
        }
        return out;
    }
}
