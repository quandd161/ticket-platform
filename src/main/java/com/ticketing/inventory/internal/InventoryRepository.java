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
        return insertGa(performanceId, sectionId, priceZoneId, total, 1);
    }

    /**
     * @param buckets 1 = một dòng kho như v0–v2b. &gt; 1 = toàn bộ vé chia đều vào {@code buckets} dòng
     *                {@code ga_inventory_bucket} (phần dư dồn vào các bucket đầu), {@code ga_inventory.available} = 0.
     */
    long insertGa(long performanceId, long sectionId, long priceZoneId, int total, int buckets) {
        boolean bucketed = buckets > 1;
        long id = jdbc.sql("""
                INSERT INTO ga_inventory (performance_id, section_id, price_zone_id, total, available)
                VALUES (?, ?, ?, ?, ?) RETURNING id""")
                .params(performanceId, sectionId, priceZoneId, total, bucketed ? 0 : total)
                .query(Long.class).single();
        if (bucketed) {
            jdbc.sql("""
                    INSERT INTO ga_inventory_bucket (ga_inventory_id, bucket_no, available)
                    SELECT ?, b, ? / ? + CASE WHEN b < ? % ? THEN 1 ELSE 0 END
                    FROM generate_series(0, ? - 1) AS b""")
                    .params(id, total, buckets, total, buckets, buckets)
                    .update();
        }
        return id;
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
                SELECT g.id, g.section_id, g.price_zone_id, g.total,
                       g.available + coalesce((SELECT sum(b.available) FROM ga_inventory_bucket b
                                               WHERE b.ga_inventory_id = g.id), 0)::int
                FROM ga_inventory g WHERE g.performance_id = ? ORDER BY g.id""")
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
            jdbc.sql("INSERT INTO hold_item (hold_id, seat_id, ga_inventory_id, quantity, bucket_no) VALUES (?, ?, ?, ?, ?)")
                    .params(h.id(), item.seatId(), item.gaInventoryId(), item.quantity(), item.bucketNo())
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
        return jdbc.sql("SELECT seat_id, ga_inventory_id, quantity, bucket_no FROM hold_item WHERE hold_id = ? ORDER BY id")
                .param(holdId)
                .query((rs, i) -> new Hold.Item(rs.getObject(1, Long.class), rs.getObject(2, Long.class),
                        rs.getInt(3), rs.getObject(4, Integer.class)))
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
                      WHERE hold_id = ANY(?) AND ga_inventory_id IS NOT NULL AND bucket_no IS NULL
                      GROUP BY ga_inventory_id ORDER BY ga_inventory_id) s
                WHERE g.id = s.ga_inventory_id""")
                .param(ids).update();
        // Khoá bucket theo thứ tự trước (UPDATE ... FROM không đảm bảo thứ tự) → không deadlock với việc gom vé.
        List<Integer> locked = jdbc.sql("""
                SELECT b.bucket_no FROM ga_inventory_bucket b
                WHERE (b.ga_inventory_id, b.bucket_no) IN (SELECT ga_inventory_id, bucket_no FROM hold_item
                                                           WHERE hold_id = ANY(?) AND bucket_no IS NOT NULL)
                ORDER BY b.ga_inventory_id, b.bucket_no FOR UPDATE OF b""")
                .param(ids).query(Integer.class).list();
        if (!locked.isEmpty()) {
            returnToBuckets(ids);
        }
        jdbc.sql("""
                UPDATE seat_inventory SET status = 'AVAILABLE', hold_id = NULL, version = version + 1, updated_at = now()
                WHERE hold_id = ANY(?) AND status = 'HELD'""")
                .param(ids).update();
    }

    private void returnToBuckets(SqlArrayValue ids) {
        jdbc.sql("""
                UPDATE ga_inventory_bucket b SET available = b.available + s.qty
                FROM (SELECT ga_inventory_id, bucket_no, sum(quantity)::int AS qty FROM hold_item
                      WHERE hold_id = ANY(?) AND ga_inventory_id IS NOT NULL AND bucket_no IS NOT NULL
                      GROUP BY ga_inventory_id, bucket_no ORDER BY ga_inventory_id, bucket_no) s
                WHERE b.ga_inventory_id = s.ga_inventory_id AND b.bucket_no = s.bucket_no""")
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
