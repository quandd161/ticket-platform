package com.ticketing.pricing.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PricingRepository {

    private static final String COLUMNS = """
            price_zone_id, performance_id, capacity, min_price, max_price, max_step_percent, interval_seconds, sell_out_by, last_run_at, last_sold""";

    private final JdbcClient jdbc;

    PricingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void save(PricingRule r) {
        jdbc.sql("INSERT INTO pricing_rule (" + COLUMNS + """
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (price_zone_id) DO UPDATE SET min_price = excluded.min_price, max_price = excluded.max_price,
                    max_step_percent = excluded.max_step_percent, interval_seconds = excluded.interval_seconds, sell_out_by = excluded.sell_out_by""")
                .params(r.priceZoneId(), r.performanceId(), r.capacity(), r.minPrice(), r.maxPrice(), r.maxStepPercent(), r.intervalSeconds(),
                        Timestamp.from(r.sellOutBy()), Timestamp.from(r.lastRunAt()), r.lastSold()).update();
    }

    void delete(long priceZoneId) {
        jdbc.sql("DELETE FROM pricing_rule WHERE price_zone_id = ?").param(priceZoneId).update();
    }

    Optional<PricingRule> find(long priceZoneId) {
        return select("price_zone_id = ?", priceZoneId).stream().findFirst();
    }

    List<PricingRule> ofPerformance(long performanceId) {
        return select("performance_id = ? ORDER BY price_zone_id", performanceId);
    }

    List<Long> due(Instant now) {
        return jdbc.sql("""
                SELECT price_zone_id FROM pricing_rule WHERE sell_out_by > ? AND last_run_at + interval_seconds * interval '1 second' <= ?
                ORDER BY last_run_at""").params(Timestamp.from(now), Timestamp.from(now)).query(Long.class).list();
    }

    /** Khoá luật nếu vẫn tới lượt. Nhiều instance cùng chạy thì mỗi chu kỳ chỉ một instance quyết định. */
    Optional<PricingRule> lockDue(long priceZoneId, Instant now) {
        return select("price_zone_id = ? AND last_run_at + interval_seconds * interval '1 second' <= ? FOR UPDATE SKIP LOCKED", priceZoneId,
                Timestamp.from(now)).stream().findFirst();
    }

    void ran(long priceZoneId, Instant at, long sold) {
        jdbc.sql("UPDATE pricing_rule SET last_run_at = ?, last_sold = ? WHERE price_zone_id = ?").params(Timestamp.from(at), sold, priceZoneId).update();
    }

    private List<PricingRule> select(String where, Object... params) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM pricing_rule WHERE " + where).params(params)
                .query((rs, i) -> new PricingRule(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getLong(4), rs.getLong(5), rs.getInt(6), rs.getInt(7),
                        rs.getTimestamp(8).toInstant(), rs.getTimestamp(9).toInstant(), rs.getLong(10))).list();
    }
}
