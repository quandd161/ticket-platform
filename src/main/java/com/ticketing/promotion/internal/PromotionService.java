package com.ticketing.promotion.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Locale;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.promotion.PromotionApi;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Voucher là kho nóng thứ hai (ADR-0017), dùng lại bài học của kho vé: kiểm tra trước bằng câu đọc, trừ bằng một UPDATE có điều kiện
 * nằm cuối transaction. Thứ tự khoá: đơn → lượt dùng → voucher.
 */
@Service
class PromotionService implements PromotionApi {

    record Voucher(long id, String code, Long performanceId, Integer percentOff, Long amountOff, Long maxDiscount, long minOrderAmount,
            Instant startsAt, Instant endsAt, int total, int remaining) {

        long discountOn(long subtotal) {
            long raw = percentOff != null ? Math.multiplyExact(subtotal, (long) percentOff) / 100 : amountOff;
            return Math.min(subtotal, maxDiscount == null ? raw : Math.min(raw, maxDiscount));
        }
    }

    private final JdbcClient jdbc;
    private final Clock clock;
    private final MeterRegistry meters;

    PromotionService(JdbcClient jdbc, Clock clock, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.meters = meters;
    }

    Voucher create(Voucher v) {
        jdbc.sql("""
                INSERT INTO voucher (code, performance_id, percent_off, amount_off, max_discount, min_order_amount, starts_at, ends_at,
                                     total, remaining)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(normalize(v.code()), v.performanceId(), v.percentOff(), v.amountOff(), v.maxDiscount(), v.minOrderAmount(),
                        Timestamp.from(v.startsAt()), Timestamp.from(v.endsAt()), v.total(), v.total()).update();
        return find(v.code());
    }

    Voucher find(String code) {
        return jdbc.sql("""
                SELECT id, code, performance_id, percent_off, amount_off, max_discount, min_order_amount, starts_at, ends_at, total, remaining
                FROM voucher WHERE code = ?""").param(normalize(code))
                .query((rs, i) -> new Voucher(rs.getLong(1), rs.getString(2), rs.getObject(3, Long.class), rs.getObject(4, Integer.class),
                        rs.getObject(5, Long.class), rs.getObject(6, Long.class), rs.getLong(7), rs.getTimestamp(8).toInstant(),
                        rs.getTimestamp(9).toInstant(), rs.getInt(10), rs.getInt(11)))
                .optional().orElseThrow(() -> invalid("This voucher does not exist"));
    }

    private static String normalize(String code) {
        return code.strip().toUpperCase(Locale.ROOT);
    }

    @Override
    public void check(String code) {
        usable(code);
    }

    private Voucher usable(String code) {
        Voucher v = find(code);
        Instant now = clock.instant();
        if (now.isBefore(v.startsAt()) || !now.isBefore(v.endsAt())) {
            throw invalid("This voucher is not valid now");
        }
        if (v.remaining() == 0) {
            throw exhausted();
        }
        return v;
    }

    @Override
    public Discount quote(String code, long performanceId, long subtotal) {
        Voucher v = usable(code);
        if (v.performanceId() != null && v.performanceId() != performanceId) {
            throw invalid("This voucher is for another performance");
        }
        if (subtotal < v.minOrderAmount()) {
            throw invalid("This voucher needs an order of at least " + v.minOrderAmount());
        }
        return new Discount(v.id(), v.discountOn(subtotal));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void redeem(Discount discount, UUID orderId, long userId) {
        int inserted = jdbc.sql("""
                INSERT INTO voucher_redemption (order_id, voucher_id, user_id, discount) VALUES (?, ?, ?, ?)
                ON CONFLICT (voucher_id, user_id) WHERE released_at IS NULL DO NOTHING""")
                .params(orderId, discount.voucherId(), userId, discount.amount()).update();
        if (inserted == 0) {
            count("already-used", 1);
            throw new BusinessException(HttpStatus.CONFLICT, "voucher-already-used", "You have already used this voucher");
        }
        if (jdbc.sql("UPDATE voucher SET remaining = remaining - 1 WHERE id = ? AND remaining > 0").param(discount.voucherId()).update() == 0) {
            throw exhausted();
        }
        count("redeemed", 1);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void release(Collection<UUID> orderIds) {
        // Khoá các voucher theo thứ tự id, để hai lô trả lượt không chờ vòng nhau.
        int released = jdbc.sql("""
                WITH back AS (UPDATE voucher_redemption SET released_at = now()
                              WHERE order_id = ANY(?) AND released_at IS NULL RETURNING voucher_id),
                     per_voucher AS (SELECT voucher_id, count(*) AS n FROM back GROUP BY voucher_id),
                     locked AS (SELECT v.id, p.n FROM voucher v JOIN per_voucher p ON p.voucher_id = v.id ORDER BY v.id FOR UPDATE OF v)
                UPDATE voucher v SET remaining = v.remaining + locked.n FROM locked WHERE v.id = locked.id RETURNING locked.n""")
                .param(new SqlArrayValue("uuid", orderIds.toArray())).query(Integer.class).list().stream().mapToInt(Integer::intValue).sum();
        if (released > 0) {
            count("released", released);
        }
    }

    private BusinessException exhausted() {
        count("exhausted", 1);
        return new BusinessException(HttpStatus.CONFLICT, "voucher-exhausted", "This voucher has been used up");
    }

    private static BusinessException invalid(String detail) {
        return new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "voucher-invalid", detail);
    }

    private void count(String outcome, int n) {
        meters.counter("ticketing.vouchers", "outcome", outcome).increment(n);
    }
}
