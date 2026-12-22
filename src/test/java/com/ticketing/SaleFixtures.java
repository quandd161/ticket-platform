package com.ticketing;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Test chọn sẵn id suất diễn (>= 6000, xa dải sequence) nên phải tự tạo các dòng cha và đợt bán. */
public final class SaleFixtures {

    private SaleFixtures() {
    }

    /** Suất diễn {@code performanceId} đang mở bán. @return id đợt bán */
    public static long openSale(JdbcClient jdbc, long performanceId, int perUserLimit) {
        jdbc.sql("INSERT INTO venue (id, name, city) VALUES (?, 'Test', 'HCM')").param(performanceId).update();
        jdbc.sql("INSERT INTO event (id, name, organizer, status) VALUES (?, 'Test', 'Test', 'PUBLISHED')").param(performanceId).update();
        jdbc.sql("""
                INSERT INTO performance (id, event_id, venue_id, starts_at, status)
                VALUES (?, ?, ?, now() + interval '7 days', 'ON_SALE')""")
                .params(performanceId, performanceId, performanceId).update();
        return jdbc.sql("""
                INSERT INTO sale_phase (performance_id, kind, starts_at, ends_at, per_user_limit)
                VALUES (?, 'GENERAL', now() - interval '1 hour', now() + interval '1 day', ?) RETURNING id""")
                .params(performanceId, perUserLimit).query(Long.class).single();
    }
}
