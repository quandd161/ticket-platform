package com.ticketing.inventory.internal;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Kiểm tra invariant #1 (không oversell, cả vé đứng lẫn ghế), #2 (giới hạn mỗi user), #3 (hold quá hạn đã trả kho) và #5 (Redis = DB, v3)
 * cho một suất diễn. Cùng logic với scripts/check-invariants.sql. Chỉ dùng cho dev/load test.
 */
@RestController
class InvariantController {

    private final JdbcClient jdbc;
    private final ObjectProvider<RedisStock> redisStock; // chỉ có ở v3

    InvariantController(JdbcClient jdbc, ObjectProvider<RedisStock> redisStock) {
        this.jdbc = jdbc;
        this.redisStock = redisStock;
    }

    /** Invariant #5. {@code unsettled > 0}: DB chưa bắt kịp, chưa kết luận được. */
    record RedisCheck(long gaInventoryId, int redisAvailable, int dbAvailable, int unsettled, boolean ok) {
    }

    record GaCheck(long gaInventoryId, int total, int available, int held, int sold, int oversold, boolean ok) {
    }

    /** @param mismatches ghế và hold không khớp nhau: hai hold cùng giữ một ghế, ghế bị giữ mà không có hold, bán sai đơn... */
    record SeatCheck(int total, int available, int held, int sold, long mismatches) {
    }

    record Report(long performanceId, boolean ok, List<GaCheck> ga, SeatCheck seats, long overdueActiveHolds, long quotaViolations, long orderMismatches,
            long paymentMismatches,
            List<RedisCheck> redis) {
    }

    @GetMapping("/api/admin/invariants/{performanceId}")
    Report check(@PathVariable long performanceId) {
        List<GaCheck> ga = jdbc.sql("""
                SELECT g.id, g.total,
                       -- v2c: vé còn lại nằm ở dòng chính + các bucket
                       g.available + coalesce((SELECT sum(b.available) FROM ga_inventory_bucket b
                                               WHERE b.ga_inventory_id = g.id), 0)::int AS available,
                       coalesce(sum(hi.quantity) FILTER (WHERE h.status = 'ACTIVE'), 0)::int    AS held,
                       coalesce(sum(hi.quantity) FILTER (WHERE h.status = 'CONVERTED'), 0)::int AS sold
                FROM ga_inventory g
                LEFT JOIN hold_item hi ON hi.ga_inventory_id = g.id
                LEFT JOIN hold h ON h.id = hi.hold_id
                WHERE g.performance_id = ?
                GROUP BY g.id ORDER BY g.id""")
                .param(performanceId)
                .query((rs, i) -> {
                    int total = rs.getInt(2), available = rs.getInt(3), held = rs.getInt(4), sold = rs.getInt(5);
                    int oversold = Math.max(0, held + sold - total);
                    boolean ok = available >= 0 && total == available + held + sold;
                    return new GaCheck(rs.getLong(1), total, available, held, sold, oversold, ok);
                })
                .list();
        SeatCheck seats = seats(performanceId);
        long overdue = jdbc.sql("""
                SELECT count(*) FROM hold
                WHERE performance_id = ? AND status = 'ACTIVE' AND expires_at < now() - interval '30 seconds'""")
                .param(performanceId).query(Long.class).single();
        // #2: bộ đếm của campaign khớp với hold và không vượt giới hạn. Công cụ kiểm tra nên đọc thẳng bảng module khác.
        long quota = jdbc.sql("""
                WITH held AS (
                    SELECT h.user_id, h.sale_phase_id, sum(hi.quantity) AS quantity
                    FROM hold h JOIN hold_item hi ON hi.hold_id = h.id
                    WHERE h.performance_id = :perf AND h.status IN ('ACTIVE', 'CONVERTED') AND h.sale_phase_id IS NOT NULL
                    GROUP BY h.user_id, h.sale_phase_id),
                counted AS (
                    SELECT up.user_id, up.sale_phase_id, up.quantity, sp.per_user_limit
                    FROM user_purchase up JOIN sale_phase sp ON sp.id = up.sale_phase_id
                    WHERE sp.performance_id = :perf)
                SELECT count(*) FROM counted c FULL JOIN held USING (user_id, sale_phase_id)
                WHERE coalesce(c.quantity, 0) <> coalesce(held.quantity, 0) OR c.quantity > c.per_user_limit""")
                .param("perf", performanceId).query(Long.class).single();
        // Vé đã bán (hold CONVERTED) khi và chỉ khi có đơn đã trả tiền.
        long orders = jdbc.sql("""
                SELECT (SELECT count(*) FROM hold h LEFT JOIN orders o ON o.hold_id = h.id
                        WHERE h.performance_id = :perf
                          AND (h.status = 'CONVERTED') <> (coalesce(o.status, '') IN ('PAID', 'TICKET_ISSUED')))
                     + (SELECT count(*) FROM orders o
                        WHERE o.performance_id = :perf AND o.status IN ('PAID', 'TICKET_ISSUED')
                          AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.id = o.hold_id))""")
                .param("perf", performanceId).query(Long.class).single();
        // Tiền được giữ thì đơn phải là đã trả tiền. Khoản khác phải nằm ở REFUND_PENDING/REFUNDED.
        long payments = jdbc.sql("""
                SELECT count(*) FROM payment p JOIN orders o ON o.id = p.order_id
                WHERE o.performance_id = ? AND p.status = 'SUCCEEDED' AND o.status NOT IN ('PAID', 'TICKET_ISSUED')""")
                .param(performanceId).query(Long.class).single();
        List<RedisCheck> redis = new ArrayList<>();
        redisStock.ifAvailable(stock -> ga.forEach(g -> stock.level(g.gaInventoryId()).ifPresent(l -> redis.add(
                new RedisCheck(g.gaInventoryId(), l.available(), g.available(), l.unsettled(),
                        l.unsettled() == 0 && l.available() == g.available())))));
        boolean ok = ga.stream().allMatch(GaCheck::ok) && seats.mismatches() == 0 && overdue == 0 && quota == 0 && orders == 0 && payments == 0
                && redis.stream().allMatch(RedisCheck::ok);
        return new Report(performanceId, ok, ga, seats, overdue, quota, orders, payments, redis);
    }

    /** Mỗi ghế HELD ứng với đúng một hold ACTIVE, mỗi ghế SOLD ứng với đúng một hold CONVERTED của cùng đơn, và ngược lại. */
    private SeatCheck seats(long performanceId) {
        return jdbc.sql("""
                WITH expected AS (
                    SELECT hi.seat_id, h.id AS hold_id, h.order_id, h.status
                    FROM hold h JOIN hold_item hi ON hi.hold_id = h.id
                    WHERE h.performance_id = :perf AND h.status IN ('ACTIVE', 'CONVERTED') AND hi.seat_id IS NOT NULL),
                actual AS (SELECT * FROM seat_inventory WHERE performance_id = :perf),
                mismatches AS (
                    SELECT 1 FROM (SELECT * FROM actual WHERE status IN ('HELD', 'SOLD')) a
                    FULL JOIN expected e ON e.seat_id = a.seat_id
                         AND ((a.status = 'HELD' AND e.status = 'ACTIVE' AND a.hold_id = e.hold_id)
                              OR (a.status = 'SOLD' AND e.status = 'CONVERTED' AND a.order_id = e.order_id))
                    WHERE a.seat_id IS NULL OR e.seat_id IS NULL)
                SELECT count(*), count(*) FILTER (WHERE status = 'AVAILABLE'), count(*) FILTER (WHERE status = 'HELD'),
                       count(*) FILTER (WHERE status = 'SOLD'), (SELECT count(*) FROM mismatches)
                FROM actual""")
                .param("perf", performanceId)
                .query((rs, i) -> new SeatCheck(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getLong(5)))
                .single();
    }
}
