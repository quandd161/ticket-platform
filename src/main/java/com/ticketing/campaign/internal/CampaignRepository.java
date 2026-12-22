package com.ticketing.campaign.internal;

import java.sql.Timestamp;
import java.util.Collection;
import java.util.List;
import java.util.function.Function;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.campaign.Quota;
import com.ticketing.campaign.SalePhase;

@Repository
class CampaignRepository {

    /** Gộp theo (user, đợt) để mỗi dòng chỉ bị đụng một lần trong một câu lệnh. */
    private static final String REQUESTED = """
            (SELECT user_id, sale_phase_id, sum(quantity)::int AS quantity
             FROM unnest(?, ?, ?) AS t(user_id, sale_phase_id, quantity)
             GROUP BY user_id, sale_phase_id)""";

    private final JdbcClient jdbc;

    CampaignRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    long insertPhase(long performanceId, SalePhase p) {
        return jdbc.sql("""
                INSERT INTO sale_phase (performance_id, kind, starts_at, ends_at, per_user_limit)
                VALUES (?, ?, ?, ?, ?) RETURNING id""")
                .params(performanceId, p.kind().name(), Timestamp.from(p.startsAt()), Timestamp.from(p.endsAt()),
                        p.perUserLimit())
                .query(Long.class).single();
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

    /**
     * Kiểm tra giới hạn và cộng trong một câu, nên hai request song song của cùng user không thể cùng lọt.
     * ORDER BY → mọi transaction khoá các dòng theo cùng thứ tự.
     *
     * @return số dòng (user, đợt) được cộng; ít hơn số yêu cầu = có user vượt giới hạn
     */
    int acquire(Collection<Quota> quotas) {
        return jdbc.sql("""
                INSERT INTO user_purchase AS up (user_id, sale_phase_id, quantity)
                SELECT q.user_id, q.sale_phase_id, q.quantity
                FROM %s q JOIN sale_phase s ON s.id = q.sale_phase_id
                WHERE q.quantity <= s.per_user_limit
                ORDER BY q.user_id, q.sale_phase_id
                ON CONFLICT (user_id, sale_phase_id) DO UPDATE SET quantity = up.quantity + excluded.quantity
                WHERE up.quantity + excluded.quantity
                      <= (SELECT s.per_user_limit FROM sale_phase s WHERE s.id = excluded.sale_phase_id)"""
                .formatted(REQUESTED))
                .params(arrays(quotas)).update();
    }

    void giveBack(Collection<Quota> quotas) {
        // Khoá theo thứ tự trước (UPDATE ... FROM không đảm bảo thứ tự) → hai lô chồng nhau không deadlock.
        jdbc.sql("""
                SELECT up.user_id FROM user_purchase up
                JOIN %s q ON q.user_id = up.user_id AND q.sale_phase_id = up.sale_phase_id
                ORDER BY up.user_id, up.sale_phase_id FOR UPDATE OF up""".formatted(REQUESTED))
                .params(arrays(quotas)).query(Long.class).list();
        jdbc.sql("""
                UPDATE user_purchase up SET quantity = up.quantity - q.quantity
                FROM %s q WHERE q.user_id = up.user_id AND q.sale_phase_id = up.sale_phase_id""".formatted(REQUESTED))
                .params(arrays(quotas)).update();
    }

    private static List<Object> arrays(Collection<Quota> quotas) {
        return List.of(array("bigint", quotas, Quota::userId), array("bigint", quotas, Quota::salePhaseId),
                array("int", quotas, Quota::quantity));
    }

    private static SqlArrayValue array(String type, Collection<Quota> rows, Function<Quota, ?> column) {
        return new SqlArrayValue(type, rows.stream().map(column).toArray());
    }
}
