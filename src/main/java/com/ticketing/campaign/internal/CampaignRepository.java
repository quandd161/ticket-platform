package com.ticketing.campaign.internal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.ticketing.campaign.SalePhase;
import com.ticketing.campaign.SalePhaseLookup.PhaseOf;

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

    /** FOR SHARE chặn {@link #lockPhase} và {@link #lockPhases}, không chặn lẫn nhau. */
    Optional<PhaseOf> sharePhase(long phaseId) {
        return jdbc.sql("""
                SELECT id, kind, starts_at, ends_at, per_user_limit, earliest_end, performance_id FROM sale_phase WHERE id = ? FOR SHARE""")
                .param(phaseId).query((rs, i) -> new PhaseOf(rs.getLong(7), phase(rs))).optional();
    }

    /** @param drawn đã bốc thăm */
    record Locked(long performanceId, SalePhase phase, Access access, boolean drawn) {
    }

    /** Chờ các transaction đang đăng ký, nhập mã, đặt nhắc hoặc bốc thăm trên đợt này xong, rồi chặn cái mới. */
    Optional<Locked> lockPhase(long phaseId) {
        return jdbc.sql("""
                SELECT id, kind, starts_at, ends_at, per_user_limit, earliest_end, performance_id, access_code_hash, registration_ends_at,
                       winner_count, lottery_seed, drawn_at IS NOT NULL
                FROM sale_phase WHERE id = ? FOR UPDATE""")
                .param(phaseId)
                .query((rs, i) -> new Locked(rs.getLong(7), phase(rs), new Access(rs.getString(8), instant(rs.getTimestamp(9)),
                        rs.getObject(10, Integer.class), rs.getBytes(11)), rs.getBoolean(12)))
                .optional();
    }

    /** Chờ người đang sửa hay đặt nhắc, không chờ người đang đăng ký bốc thăm. */
    List<Long> lockPhases(long performanceId) {
        return jdbc.sql("SELECT id FROM sale_phase WHERE performance_id = ? ORDER BY id FOR NO KEY UPDATE").param(performanceId).query(Long.class).list();
    }

    /** Loại đợt và seed bốc thăm không đổi được. */
    void updatePhase(SalePhase p, Access a) {
        jdbc.sql("""
                UPDATE sale_phase SET starts_at = ?, ends_at = ?, per_user_limit = ?, access_code_hash = ?, registration_ends_at = ?, winner_count = ?
                WHERE id = ?""")
                .params(Timestamp.from(p.startsAt()), Timestamp.from(p.endsAt()), p.perUserLimit(), a.codeHash(),
                        a.registrationEndsAt() == null ? null : Timestamp.from(a.registrationEndsAt()), a.winnerCount(), p.id())
                .update();
    }

    /** Đổi giờ đóng của đợt đã mở, và nhớ lại giờ sớm nhất trong các giờ cũ. */
    void changeEnd(long phaseId, Instant endsAt) {
        jdbc.sql("UPDATE sale_phase SET earliest_end = least(earliest_end, ends_at), ends_at = ? WHERE id = ?").params(Timestamp.from(endsAt), phaseId).update();
    }

    boolean hasRegistrations(long phaseId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM sale_phase_registration WHERE sale_phase_id = ?)").param(phaseId).query(Boolean.class).single();
    }

    void deletePhase(long phaseId) {
        jdbc.sql("DELETE FROM sale_phase_access WHERE sale_phase_id = ?").param(phaseId).update();
        jdbc.sql("DELETE FROM sale_phase WHERE id = ?").param(phaseId).update();
    }

    private static SalePhase phase(ResultSet rs) throws SQLException {
        return new SalePhase(rs.getLong(1), SalePhase.Kind.valueOf(rs.getString(2)), rs.getTimestamp(3).toInstant(), rs.getTimestamp(4).toInstant(),
                rs.getInt(5), instant(rs.getTimestamp(6)));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    void close(long performanceId) {
        jdbc.sql("INSERT INTO sale_closed (performance_id) VALUES (?) ON CONFLICT DO NOTHING").param(performanceId).update();
    }

    boolean isClosed(long performanceId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM sale_closed WHERE performance_id = ?)").param(performanceId).query(Boolean.class).single();
    }

    /** Rỗng khi suất diễn đã đóng bán. */
    List<SalePhase> phases(long performanceId) {
        return jdbc.sql("""
                SELECT id, kind, starts_at, ends_at, per_user_limit, earliest_end FROM sale_phase s
                WHERE performance_id = ? AND NOT EXISTS (SELECT 1 FROM sale_closed c WHERE c.performance_id = s.performance_id)
                ORDER BY starts_at, id""")
                .param(performanceId)
                .query((rs, i) -> phase(rs)).list();
    }
}
