package com.ticketing.campaign.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.ticketing.campaign.SalePhase;

@Repository
class SaleAccessRepository {

    record Phase(long id, SalePhase.Kind kind, String codeHash, Instant endsAt, Instant registrationEndsAt, Integer winnerCount,
            byte[] seed, Instant drawnAt) {
    }

    private final JdbcClient jdbc;

    SaleAccessRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Phase> phase(long id) {
        return jdbc.sql("""
                SELECT id, kind, access_code_hash, ends_at, registration_ends_at, winner_count, lottery_seed, drawn_at
                FROM sale_phase WHERE id = ?""")
                .param(id)
                .query((rs, i) -> new Phase(rs.getLong(1), SalePhase.Kind.valueOf(rs.getString(2)), rs.getString(3),
                        rs.getTimestamp(4).toInstant(), instant(rs.getTimestamp(5)), rs.getObject(6, Integer.class),
                        rs.getBytes(7), instant(rs.getTimestamp(8))))
                .optional();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    /** Đợt vừa bị xoá thì không ghi gì. */
    void grant(long phaseId, long userId) {
        jdbc.sql("""
                WITH phase AS (SELECT id FROM sale_phase WHERE id = ? FOR KEY SHARE)
                INSERT INTO sale_phase_access (sale_phase_id, user_id) SELECT id, ? FROM phase ON CONFLICT DO NOTHING""")
                .params(phaseId, userId).update();
    }

    /**
     * KEY SHARE xung đột với lock của {@link #lockPhaseToDraw}: đăng ký chen vào lúc bốc thăm hoặc được tính, hoặc bị từ chối.
     *
     * @return false nếu đã hết hạn đăng ký, hoặc đã đăng ký rồi
     */
    boolean register(long phaseId, long userId, String deviceId, Instant now) {
        return jdbc.sql("""
                WITH open AS (SELECT id FROM sale_phase
                              WHERE id = ? AND registration_ends_at > ? AND drawn_at IS NULL
                                    AND performance_id NOT IN (SELECT performance_id FROM sale_closed) FOR KEY SHARE)
                INSERT INTO sale_phase_registration (sale_phase_id, user_id, device_id)
                SELECT id, ?, ? FROM open ON CONFLICT DO NOTHING""")
                .params(phaseId, Timestamp.from(now), userId, deviceId).update() == 1;
    }

    boolean isRegistered(long phaseId, long userId) {
        return jdbc.sql("SELECT count(*) FROM sale_phase_registration WHERE sale_phase_id = ? AND user_id = ?")
                .params(phaseId, userId).query(Long.class).single() > 0;
    }

    long registrations(long phaseId) {
        return jdbc.sql("SELECT count(*) FROM sale_phase_registration WHERE sale_phase_id = ?").param(phaseId)
                .query(Long.class).single();
    }

    // ---------- bốc thăm, gọi trong transaction ----------

    /** Một đợt đã đóng đăng ký mà chưa bốc thăm. SKIP LOCKED → nhiều instance không bốc cùng một đợt. */
    Optional<Long> lockPhaseToDraw(Instant now) {
        return jdbc.sql("""
                SELECT id FROM sale_phase
                WHERE kind = 'VERIFIED_FAN' AND drawn_at IS NULL AND registration_ends_at <= ?
                      AND performance_id NOT IN (SELECT performance_id FROM sale_closed)
                ORDER BY registration_ends_at LIMIT 1 FOR UPDATE SKIP LOCKED""")
                .param(Timestamp.from(now)).query(Long.class).optional();
    }

    /**
     * Xếp hạng theo sha256(seed + user_id) rồi lấy {@code winner_count} người đầu. Có seed thì ai cũng tính lại được.
     * Thiết bị có quá nhiều tài khoản thì mọi tài khoản của nó bị loại.
     */
    int draw(long phaseId, int maxAccountsPerDevice) {
        return jdbc.sql("""
                INSERT INTO sale_phase_access (sale_phase_id, user_id)
                SELECT sale_phase_id, user_id
                FROM (SELECT r.sale_phase_id, r.user_id, s.lottery_seed,
                             count(*) OVER (PARTITION BY r.device_id) AS accounts
                      FROM sale_phase_registration r JOIN sale_phase s ON s.id = r.sale_phase_id
                      WHERE s.id = ?) e
                WHERE accounts <= ?
                ORDER BY sha256(lottery_seed || convert_to(user_id::text, 'UTF8'))
                LIMIT (SELECT winner_count FROM sale_phase WHERE id = ?)""")
                .params(phaseId, maxAccountsPerDevice, phaseId).update();
    }

    void markDrawn(long phaseId, Instant now) {
        jdbc.sql("UPDATE sale_phase SET drawn_at = ? WHERE id = ?").params(Timestamp.from(now), phaseId).update();
    }
}
