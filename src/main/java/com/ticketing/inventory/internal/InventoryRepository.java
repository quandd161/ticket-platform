package com.ticketing.inventory.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.inventory.GaAvailability;

@Repository
class InventoryRepository {

    /**
     * Nối vào câu cuối của transaction: hai lệnh đi trong một lượt gửi, câu trước lỗi thì Postgres bỏ qua COMMIT. Driver thấy transaction đã
     * đóng nên lời gọi commit của Spring sau đó không gửi gì. Chỉ dùng trong transaction do chính mình mở.
     */
    static final String THEN_COMMIT = "; COMMIT";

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
                INSERT INTO hold (id, performance_id, user_id, sale_phase_id, status, idempotency_key, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(h.id(), h.performanceId(), h.userId(), h.salePhaseId(), h.status().name(), h.idempotencyKey(),
                        Timestamp.from(h.expiresAt()), Timestamp.from(h.createdAt()))
                .update();
        if (h.seated()) {
            jdbc.sql("INSERT INTO hold_item (hold_id, seat_id, quantity) SELECT ?, unnest(?), 1")
                    .params(h.id(), new SqlArrayValue("bigint", h.seatIds().toArray())).update();
            return;
        }
        for (Hold.Item item : h.items()) {
            jdbc.sql("INSERT INTO hold_item (hold_id, seat_id, ga_inventory_id, quantity, bucket_no) VALUES (?, ?, ?, ?, ?)")
                    .params(h.id(), item.seatId(), item.gaInventoryId(), item.quantity(), item.bucketNo())
                    .update();
        }
    }

    Optional<Hold> findHold(UUID id) {
        return jdbc.sql("""
                SELECT id, performance_id, user_id, sale_phase_id, status, idempotency_key, expires_at, created_at
                FROM hold WHERE id = ?""")
                .param(id)
                .query((rs, i) -> new Hold(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3),
                        rs.getObject(4, Long.class), Hold.Status.valueOf(rs.getString(5)), rs.getString(6),
                        rs.getTimestamp(7).toInstant(), rs.getTimestamp(8).toInstant(), List.of()))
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
    boolean transitionFromActive(UUID holdId, Hold.Status to) {
        return jdbc.sql("UPDATE hold SET status = ?, updated_at = now() WHERE id = ? AND status = 'ACTIVE'")
                .params(to.name(), holdId)
                .update() == 1;
    }

    /** Như trên, nhưng không đụng hold đã checkout: kiểm tra trong cùng câu CAS nên không đua với {@link #beginCheckout}. */
    boolean releaseByUser(UUID holdId) {
        return jdbc.sql("""
                UPDATE hold SET status = 'RELEASED', updated_at = now()
                WHERE id = ? AND status = 'ACTIVE' AND order_id IS NULL""")
                .param(holdId).update() == 1;
    }

    boolean isInCheckout(UUID holdId) {
        return jdbc.sql("SELECT count(*) FROM hold WHERE id = ? AND status = 'ACTIVE' AND order_id IS NOT NULL")
                .param(holdId).query(Long.class).single() > 0;
    }

    /** @return id đơn được gắn với hold (của lần gọi đầu); rỗng nếu hold không còn hiệu lực. */
    Optional<UUID> beginCheckout(UUID holdId, UUID proposedOrderId, Instant now) {
        return jdbc.sql("""
                UPDATE hold SET order_id = coalesce(order_id, ?), updated_at = now()
                WHERE id = ? AND status = 'ACTIVE' AND expires_at > ? RETURNING order_id""")
                .params(proposedOrderId, holdId, Timestamp.from(now)).query(UUID.class).optional();
    }

    /**
     * ACTIVE → CONVERTED, ghế HELD → SOLD. Gọi trong transaction. Đã CONVERTED cũng là true: một hold chỉ có một đơn nên
     * chính đơn đó đã bán nó.
     */
    boolean convert(UUID holdId) {
        if (transitionFromActive(holdId, Hold.Status.CONVERTED)) {
            jdbc.sql("""
                    UPDATE seat_inventory s SET status = 'SOLD', order_id = h.order_id, hold_id = NULL,
                                                version = s.version + 1, updated_at = now()
                    FROM hold h WHERE h.id = ? AND s.hold_id = h.id AND s.status = 'HELD'""")
                    .param(holdId).update();
            return true;
        }
        return findHold(holdId).filter(h -> h.status() == Hold.Status.CONVERTED).isPresent();
    }

    long priceZoneOfGa(long gaInventoryId) {
        return jdbc.sql("SELECT price_zone_id FROM ga_inventory WHERE id = ?").param(gaInventoryId)
                .query(Long.class).single();
    }

    /**
     * Chọn và đánh dấu EXPIRED một lô hold quá hạn. SKIP LOCKED → nhiều instance chạy song song an toàn.
     *
     * @param onlySeated v3: chỉ hold ghế, vì hold vé đứng phải kết thúc ở Redis trước
     */
    List<UUID> expireBatch(Instant now, Collection<UUID> keep, boolean onlySeated, int limit) {
        return jdbc.sql("""
                UPDATE hold SET status = 'EXPIRED', updated_at = now()
                WHERE id IN (SELECT id FROM hold
                             WHERE status = 'ACTIVE' AND expires_at < ? AND id <> ALL(?)
                               AND (NOT ? OR EXISTS (SELECT 1 FROM hold_item hi
                                                     WHERE hi.hold_id = hold.id AND hi.seat_id IS NOT NULL))
                             ORDER BY expires_at LIMIT ?
                             FOR UPDATE SKIP LOCKED)
                RETURNING id""")
                .params(Timestamp.from(now), new SqlArrayValue("uuid", keep.toArray()), onlySeated, limit)
                .query(UUID.class).list();
    }

    /** Quota các hold này đang chiếm (bỏ qua hold không gắn đợt bán). */
    List<Quota> quotasOf(List<UUID> holdIds) {
        return jdbc.sql("""
                SELECT h.user_id, h.sale_phase_id, sum(hi.quantity)::int
                FROM hold h JOIN hold_item hi ON hi.hold_id = h.id
                WHERE h.id = ANY(?) AND h.sale_phase_id IS NOT NULL
                GROUP BY h.user_id, h.sale_phase_id""")
                .param(new SqlArrayValue("uuid", holdIds.toArray()))
                .query((rs, i) -> Quota.toGiveBack(rs.getLong(1), rs.getLong(2), rs.getInt(3))).list();
    }

    /**
     * Trả kho cho các hold đã kết thúc (EXPIRED/RELEASED). Tăng nguyên tử, không read-modify-write. Dòng {@code ga_inventory} là dòng nóng nhất
     * nên ghi sau cùng.
     *
     * @param commit COMMIT luôn cùng câu cuối; xem {@link #THEN_COMMIT}
     */
    void returnStock(List<UUID> holdIds, boolean commit) {
        SqlArrayValue ids = new SqlArrayValue("uuid", holdIds.toArray());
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
        jdbc.sql("""
                UPDATE ga_inventory g SET available = g.available + s.qty, version = g.version + 1
                FROM (SELECT ga_inventory_id, sum(quantity)::int AS qty FROM hold_item
                      WHERE hold_id = ANY(?) AND ga_inventory_id IS NOT NULL AND bucket_no IS NULL
                      GROUP BY ga_inventory_id ORDER BY ga_inventory_id) s
                WHERE g.id = s.ga_inventory_id""" + (commit ? THEN_COMMIT : ""))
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

    // ---------- vé đã bán được trả lại từng cái (ADR-0026) ----------

    /** @return false nếu vé này đã về kho rồi */
    boolean recordReturned(UUID ticketId, UUID holdId) {
        return jdbc.sql("INSERT INTO returned_ticket (ticket_id, hold_id) VALUES (?, ?) ON CONFLICT DO NOTHING").params(ticketId, holdId).update() == 1;
    }

    /**
     * Bớt một vé khỏi hold đã bán. Hai vé của cùng một hold trả cùng lúc thì chờ nhau ở đây.
     *
     * @return dòng đã bớt, để biết trả về đâu; rỗng nếu hold không còn vé nào như vậy
     */
    Optional<Hold.Item> takeFromSold(UUID holdId, Long seatId) {
        return jdbc.sql("""
                UPDATE hold_item i SET quantity = i.quantity - 1 FROM hold h
                WHERE i.hold_id = ? AND h.id = i.hold_id AND h.status = 'CONVERTED' AND i.seat_id IS NOT DISTINCT FROM ?::bigint AND i.quantity > 0
                RETURNING i.seat_id, i.ga_inventory_id, i.bucket_no""").params(holdId, seatId)
                .query((rs, n) -> new Hold.Item(rs.getObject(1, Long.class), rs.getObject(2, Long.class), 1, rs.getObject(3, Integer.class))).optional();
    }

    /**
     * Dòng kho là dòng nóng: gọi sau cùng trong transaction.
     *
     * @param commit nếu là dòng {@code ga_inventory} thì COMMIT luôn cùng câu này; xem {@link #THEN_COMMIT}
     * @return false nếu không có chỗ nào để trả về
     */
    boolean putBack(Hold.Item item, long performanceId, boolean commit) {
        if (item.seatId() == null && item.bucketNo() == null) {
            return adjustStock(item.gaInventoryId(), 1, commit);
        }
        return (item.seatId() != null
                ? jdbc.sql("""
                        UPDATE seat_inventory SET status = 'AVAILABLE', order_id = NULL, version = version + 1, updated_at = now()
                        WHERE performance_id = ? AND seat_id = ? AND status = 'SOLD'""").params(performanceId, item.seatId())
                : jdbc.sql("UPDATE ga_inventory_bucket SET available = available + 1 WHERE ga_inventory_id = ? AND bucket_no = ?")
                        .params(item.gaInventoryId(), item.bucketNo())).update() == 1;
    }

    // ---------- v3: sổ cái ghi theo lô ----------

    record DbStock(long performanceId, int available) {
    }

    /** Dòng ga_inventory (không gồm bucket: v3 chỉ dùng dòng chính). */
    Optional<DbStock> stockOf(long gaInventoryId) {
        return jdbc.sql("SELECT performance_id, available FROM ga_inventory WHERE id = ?").param(gaInventoryId)
                .query((rs, i) -> new DbStock(rs.getLong(1), rs.getInt(2))).optional();
    }

    /** @return id các hold thật sự được thêm (bỏ qua trùng id hoặc trùng Idempotency-Key). */
    List<UUID> insertHoldsIgnoringDuplicates(List<HoldEvent> events) {
        if (events.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("""
                WITH e AS (
                    SELECT * FROM unnest(?, ?, ?, ?, ?, ?, ?, ?, ?)
                        AS t(id, performance_id, user_id, idempotency_key, expires_ms, created_ms, ga, quantity, sale_phase_id)),
                h AS (
                    INSERT INTO hold (id, performance_id, user_id, sale_phase_id, status, idempotency_key, expires_at, created_at)
                    SELECT id, performance_id, user_id, sale_phase_id, 'ACTIVE', idempotency_key,
                           to_timestamp(expires_ms / 1000.0), to_timestamp(created_ms / 1000.0) FROM e
                    ON CONFLICT DO NOTHING RETURNING id),
                i AS (
                    INSERT INTO hold_item (hold_id, ga_inventory_id, quantity)
                    SELECT DISTINCT e.id, e.ga, e.quantity FROM e JOIN h ON h.id = e.id)
                SELECT id FROM h""")
                .params(array("uuid", events, HoldEvent::holdId), array("bigint", events, HoldEvent::performanceId),
                        array("bigint", events, HoldEvent::userId), array("text", events, HoldEvent::idempotencyKey),
                        array("bigint", events, HoldEvent::expiresAtMs), array("bigint", events, HoldEvent::createdAtMs),
                        array("bigint", events, HoldEvent::gaInventoryId), array("int", events, HoldEvent::quantity),
                        array("bigint", events, HoldEvent::salePhaseId))
                .query(UUID.class).list();
    }

    /** CAS ACTIVE → {@code to} cho nhiều hold. @return id các hold thật sự đổi trạng thái. */
    List<UUID> endHolds(List<UUID> ids, Hold.Status to) {
        return ids.isEmpty() ? List.of() : jdbc.sql("""
                UPDATE hold SET status = ?, updated_at = now() WHERE id = ANY(?) AND status = 'ACTIVE' RETURNING id""")
                .params(to.name(), new SqlArrayValue("uuid", ids.toArray())).query(UUID.class).list();
    }

    List<UUID> existingHolds(List<UUID> ids) {
        return ids.isEmpty() ? List.of() : jdbc.sql("SELECT id FROM hold WHERE id = ANY(?)")
                .param(new SqlArrayValue("uuid", ids.toArray())).query(UUID.class).list();
    }

    /** @return false nếu kho sẽ âm. */
    boolean adjustStock(long gaInventoryId, int delta) {
        return adjustStock(gaInventoryId, delta, false);
    }

    private boolean adjustStock(long gaInventoryId, int delta, boolean commit) {
        return jdbc.sql("""
                UPDATE ga_inventory SET available = available + ?, version = version + 1
                WHERE id = ? AND available + ? >= 0""" + (commit ? THEN_COMMIT : ""))
                .params(delta, gaInventoryId, delta).update() == 1;
    }

    /** Hold vé đứng quá hạn, sau con trỏ {@code after} (null = từ đầu). */
    List<Hold> overdueGaHolds(Instant now, Collection<UUID> keep, Hold after, int limit) {
        return jdbc.sql("""
                SELECT h.id, h.performance_id, h.user_id, h.idempotency_key, h.expires_at, h.created_at,
                       hi.ga_inventory_id, hi.quantity, hi.bucket_no, h.sale_phase_id
                FROM hold h JOIN hold_item hi ON hi.hold_id = h.id AND hi.ga_inventory_id IS NOT NULL
                WHERE h.status = 'ACTIVE' AND h.expires_at < ? AND (h.expires_at, h.id) > (?, ?) AND h.id <> ALL(?)
                ORDER BY h.expires_at, h.id LIMIT ?""")
                .params(Timestamp.from(now), Timestamp.from(after == null ? Instant.EPOCH : after.expiresAt()),
                        after == null ? new UUID(0, 0) : after.id(), new SqlArrayValue("uuid", keep.toArray()), limit)
                .query((rs, i) -> new Hold(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3),
                        rs.getObject(10, Long.class), Hold.Status.ACTIVE,
                        rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getTimestamp(6).toInstant(),
                        List.of(new Hold.Item(null, rs.getLong(7), rs.getInt(8), rs.getObject(9, Integer.class)))))
                .list();
    }

    private static <T> SqlArrayValue array(String type, List<T> rows, Function<T, ?> column) {
        return new SqlArrayValue(type, rows.stream().map(column).toArray());
    }
}
