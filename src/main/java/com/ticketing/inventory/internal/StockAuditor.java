package com.ticketing.inventory.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.ticketing.inventory.StockAudit;

/** Kiểm tra invariant #1 (không oversell), #2 (giới hạn mỗi user), #3 (hold quá hạn đã trả kho) và #5 (Redis = DB, v3). Cùng logic với scripts/check-invariants.sql. */
@Component
class StockAuditor {

    private final JdbcClient jdbc;
    private final ObjectProvider<RedisStock> redisStock; // chỉ có ở v3

    StockAuditor(JdbcClient jdbc, ObjectProvider<RedisStock> redisStock) {
        this.jdbc = jdbc;
        this.redisStock = redisStock;
    }

    StockAudit audit(long performanceId) {
        List<StockAudit.Ga> ga = jdbc.sql("""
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
                    return new StockAudit.Ga(rs.getLong(1), total, available, held, sold, oversold, ok);
                })
                .list();
        StockAudit.Seats seats = seats(performanceId);
        long overdue = jdbc.sql("""
                SELECT count(*) FROM hold
                WHERE performance_id = ? AND status = 'ACTIVE' AND expires_at < now() - interval '30 seconds'""")
                .param(performanceId).query(Long.class).single();
        // #2: bộ đếm khớp với hold và không vượt giới hạn
        long quota = jdbc.sql("""
                WITH held AS (
                    SELECT h.user_id, h.sale_phase_id, sum(hi.quantity) AS quantity
                    FROM hold h JOIN hold_item hi ON hi.hold_id = h.id
                    WHERE h.performance_id = :perf AND h.status IN ('ACTIVE', 'CONVERTED') AND h.sale_phase_id IS NOT NULL
                    GROUP BY h.user_id, h.sale_phase_id),
                counted AS (
                    SELECT user_id, sale_phase_id, quantity, per_user_limit FROM user_purchase
                    WHERE sale_phase_id IN (SELECT DISTINCT sale_phase_id FROM hold WHERE performance_id = :perf))
                SELECT count(*) FROM counted c FULL JOIN held USING (user_id, sale_phase_id)
                WHERE coalesce(c.quantity, 0) <> coalesce(held.quantity, 0) OR c.quantity > c.per_user_limit""")
                .param("perf", performanceId).query(Long.class).single();
        List<StockAudit.Redis> redis = new ArrayList<>();
        redisStock.ifAvailable(stock -> ga.forEach(g -> stock.level(g.gaInventoryId()).ifPresent(l -> redis.add(
                new StockAudit.Redis(g.gaInventoryId(), l.available(), g.available(), l.unsettled(),
                        l.unsettled() == 0 && l.available() == g.available())))));
        return new StockAudit(ga, seats, overdue, quota, redis);
    }

    List<UUID> soldHolds(long performanceId) {
        return jdbc.sql("SELECT id FROM hold WHERE performance_id = ? AND status = 'CONVERTED'").param(performanceId)
                .query(UUID.class).list();
    }

    /** Mỗi ghế HELD ứng với đúng một hold ACTIVE, mỗi ghế SOLD ứng với đúng một hold CONVERTED của cùng đơn, và ngược lại. */
    private StockAudit.Seats seats(long performanceId) {
        return jdbc.sql("""
                WITH expected AS (
                    SELECT hi.seat_id, h.id AS hold_id, h.order_id, h.status
                    FROM hold h JOIN hold_item hi ON hi.hold_id = h.id
                    WHERE h.performance_id = :perf AND h.status IN ('ACTIVE', 'CONVERTED') AND hi.seat_id IS NOT NULL AND hi.quantity > 0),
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
                .query((rs, i) -> new StockAudit.Seats(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getLong(5)))
                .single();
    }
}
