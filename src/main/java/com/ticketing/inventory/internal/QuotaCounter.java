package com.ticketing.inventory.internal;

import java.util.Collection;
import java.util.List;
import java.util.function.Function;

import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.ticketing.campaign.SalePhase;

/**
 * Bộ đếm vé mỗi user (invariant #2, ADR-0009). Nằm ở inventory vì phải đổi trong cùng transaction với hold và kho (ADR-0016).
 * Giới hạn được chép vào từng dòng, nên không cần đọc bảng sale_phase của campaign.
 */
@Repository
class QuotaCounter {

    /** Gộp theo (user, đợt) để mỗi dòng chỉ bị đụng một lần trong một câu lệnh. */
    private static final String REQUESTED = """
            (SELECT user_id, sale_phase_id, sum(quantity)::int AS quantity, min(per_user_limit) AS per_user_limit
             FROM unnest(?, ?, ?, ?) AS t(user_id, sale_phase_id, quantity, per_user_limit)
             GROUP BY user_id, sale_phase_id)""";

    private record Key(long userId, long salePhaseId) {
    }

    private final JdbcClient jdbc;

    QuotaCounter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Cộng vào số vé đã chiếm của từng user. Gọi trong transaction của bên gọi, <b>trước</b> khi khoá dòng kho. Kiểm tra và cộng trong
     * một câu, nên hai request song song của cùng user không thể cùng lọt. ORDER BY → mọi transaction khoá theo cùng thứ tự.
     *
     * @return false nếu có user vượt giới hạn; bên gọi phải rollback vì các dòng khác có thể đã được cộng
     */
    boolean tryAcquire(Collection<Quota> quotas) {
        if (quotas.isEmpty()) {
            return true;
        }
        long expected = quotas.stream().map(q -> new Key(q.userId(), q.salePhaseId())).distinct().count();
        return jdbc.sql("""
                INSERT INTO user_purchase AS up (user_id, sale_phase_id, quantity, per_user_limit)
                SELECT q.user_id, q.sale_phase_id, q.quantity, q.per_user_limit
                FROM %s q WHERE q.quantity <= q.per_user_limit
                ORDER BY q.user_id, q.sale_phase_id
                ON CONFLICT (user_id, sale_phase_id) DO UPDATE SET
                    quantity = up.quantity + excluded.quantity,
                    per_user_limit = least(up.per_user_limit, excluded.per_user_limit)
                WHERE up.quantity + excluded.quantity <= least(up.per_user_limit, excluded.per_user_limit)""".formatted(REQUESTED))
                .params(arrays(quotas)).update() == expected;
    }

    /** Hỏi trước, không khoá: kết quả có thể cũ ngay sau đó, nên không thay được {@link #tryAcquire}. */
    boolean wouldExceed(long userId, SalePhase phase, int quantity) {
        int used = jdbc.sql("SELECT quantity FROM user_purchase WHERE user_id = ? AND sale_phase_id = ?").params(userId, phase.id())
                .query(Integer.class).optional().orElse(0);
        return used + quantity > phase.perUserLimit();
    }

    /** Trả lại số vé đã chiếm. Gọi trong transaction của bên gọi, <b>trước</b> khi khoá dòng kho. */
    void giveBack(Collection<Quota> quotas) {
        if (quotas.isEmpty()) {
            return;
        }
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
                array("int", quotas, Quota::quantity), array("int", quotas, Quota::limit));
    }

    private static SqlArrayValue array(String type, Collection<Quota> rows, Function<Quota, ?> column) {
        return new SqlArrayValue(type, rows.stream().map(column).toArray());
    }
}
