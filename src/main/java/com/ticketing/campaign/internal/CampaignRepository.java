package com.ticketing.campaign.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.ticketing.campaign.SalePhase;

@Repository
class CampaignRepository {

    private final JdbcClient jdbc;

    CampaignRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Điều kiện để được mua. PRESALE chỉ dùng {@code codeHash}, VERIFIED_FAN dùng các trường còn lại. */
    record Access(String codeHash, Instant registrationEndsAt, Integer winnerCount, byte[] seed) {
    }

    long insertPhase(long performanceId, SalePhase p, Access access) {
        Access a = access == null ? new Access(null, null, null, null) : access;
        return jdbc.sql("""
                INSERT INTO sale_phase (performance_id, kind, starts_at, ends_at, per_user_limit, access_code_hash,
                                        registration_ends_at, winner_count, lottery_seed)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""")
                .params(performanceId, p.kind().name(), Timestamp.from(p.startsAt()), Timestamp.from(p.endsAt()),
                        p.perUserLimit(), a.codeHash(),
                        a.registrationEndsAt() == null ? null : Timestamp.from(a.registrationEndsAt()), a.winnerCount(), a.seed())
                .query(Long.class).single();
    }

    boolean hasAccess(long phaseId, long userId) {
        return jdbc.sql("SELECT count(*) FROM sale_phase_access WHERE sale_phase_id = ? AND user_id = ?")
                .params(phaseId, userId).query(Long.class).single() > 0;
    }

    Optional<Long> performanceOf(long phaseId) {
        return jdbc.sql("SELECT performance_id FROM sale_phase WHERE id = ?").param(phaseId).query(Long.class).optional();
    }

    List<SalePhase> phases(long performanceId) {
        return jdbc.sql("""
                SELECT id, kind, starts_at, ends_at, per_user_limit FROM sale_phase
                WHERE performance_id = ? ORDER BY starts_at, id""")
                .param(performanceId)
                .query((rs, i) -> new SalePhase(rs.getLong(1), SalePhase.Kind.valueOf(rs.getString(2)),
                        rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(), rs.getInt(5)))
                .list();
    }
}
