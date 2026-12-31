package com.ticketing.payment.internal;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.payment.internal.GatewayClient.StatementLine;
import com.ticketing.shared.Ids;

@Repository
class StatementRepository {

    enum Direction {
        IN, OUT
    }

    record Run(long id, Instant from, Instant to, String status, Instant startedAt, Instant finishedAt, long transactions, long otherCells, long collected,
            long refunded, long paidOut, int applied, int issues, int unverified) {
    }

    record Issue(Direction direction, UUID reference, Verdict kind, UUID orderId, String ourStatus, Long ourAmount, Long ourRefunded, String gatewayStatus,
            Long gatewayAmount, Long gatewayRefunded,
            String currency, Instant foundAt, Instant checkedAt, Instant resolvedAt, String resolution, Long resolvedBy) {
    }

    record Ours(UUID id, UUID orderId, Verdict.Ours money) {
    }

    private static final Duration DEAD_AFTER = Duration.ofMinutes(2);

    private final JdbcClient jdbc;

    StatementRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- lần chạy ----------

    /**
     * @param notWithin đã có lần chạy xong trong khoảng này thì thôi (nhiều instance cùng có job); null = luôn chạy
     * @return rỗng nếu đang có lần khác chạy, hoặc vừa có lần chạy xong
     */
    Optional<Long> begin(Instant from, Instant to, Duration notWithin) {
        // App chết giữa chừng thì dòng RUNNING ở lại
        jdbc.sql("UPDATE statement_run SET status = 'FAILED', finished_at = now() WHERE status = 'RUNNING' AND heartbeat_at < now() - ? * interval '1 second'")
                .param(DEAD_AFTER.toSeconds()).update();
        return jdbc.sql("""
                INSERT INTO statement_run (from_at, to_at)
                SELECT ?, ? WHERE NOT EXISTS (SELECT 1 FROM statement_run WHERE status = 'DONE' AND started_at > now() - ? * interval '1 millisecond')
                ON CONFLICT DO NOTHING RETURNING id""")
                .params(Timestamp.from(from), Timestamp.from(to), notWithin == null ? 0 : notWithin.toMillis()).query(Long.class).optional();
    }

    /** @return false nếu lần chạy này đã bị coi là chết và người khác đang dùng bảng tạm */
    boolean heartbeat(long run) {
        return jdbc.sql("UPDATE statement_run SET heartbeat_at = now() WHERE id = ? AND status = 'RUNNING'").param(run).update() == 1;
    }

    void finish(long run, String status, long payouts, long paidOut, long otherCells, int applied, int issues, int unverified) {
        jdbc.sql("""
                UPDATE statement_run SET status = ?, finished_at = now(), transactions = l.n + ?, collected = l.collected, refunded = l.refunded, paid_out = ?,
                       other_cells = ?, applied = ?, issues = ?, unverified = ?
                FROM (SELECT count(*) AS n, coalesce(sum(amount), 0) AS collected, coalesce(sum(refunded), 0) AS refunded
                      FROM statement_line) l
                WHERE id = ? AND statement_run.status = 'RUNNING'""")
                .params(status, payouts, paidOut, otherCells, applied, issues, unverified, run).update();
    }

    void fail(long run) {
        jdbc.sql("UPDATE statement_run SET status = 'FAILED', finished_at = now() WHERE id = ? AND status = 'RUNNING'").param(run).update();
    }

    List<Run> latestRuns(int limit) {
        return runs("ORDER BY id DESC LIMIT ?", limit);
    }

    Run run(long id) {
        return runs("WHERE id = ?", id).getFirst();
    }

    private List<Run> runs(String where, Object param) {
        return jdbc.sql("""
                SELECT id, from_at, to_at, status, started_at, finished_at, transactions, other_cells, collected, refunded, paid_out, applied, issues, unverified
                FROM statement_run %s""".formatted(where)).param(param)
                .query((rs, i) -> new Run(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant(), rs.getString(4),
                        rs.getTimestamp(5).toInstant(), instant(rs.getTimestamp(6)), rs.getLong(7), rs.getLong(8), rs.getLong(9), rs.getLong(10), rs.getLong(11),
                        rs.getInt(12), rs.getInt(13), rs.getInt(14))).list();
    }

    // ---------- sao kê ----------

    void clearLines() {
        jdbc.sql("TRUNCATE statement_line").update();
    }

    void addLines(List<StatementLine> lines) {
        jdbc.sql("""
                INSERT INTO statement_line (reference, amount, refunded, currency, status) SELECT * FROM unnest(?, ?, ?, ?, ?)
                ON CONFLICT (reference) DO UPDATE SET amount = excluded.amount, refunded = excluded.refunded, currency = excluded.currency, status = excluded.status""")
                .params(new SqlArrayValue("uuid", lines.stream().map(StatementLine::reference).toArray()),
                        new SqlArrayValue("bigint", lines.stream().map(StatementLine::amount).toArray()),
                        new SqlArrayValue("bigint", lines.stream().map(StatementLine::refunded).toArray()),
                        new SqlArrayValue("text", lines.stream().map(StatementLine::currency).toArray()),
                        new SqlArrayValue("text", lines.stream().map(StatementLine::status).toArray())).update();
    }

    /**
     * Những khoản không khớp ngay, theo cả hai chiều: có ở cổng mà ta không có (hoặc khác), và ta có mà cổng không liệt kê. Chỉ là nghi vấn: sao kê được đọc
     * trước sổ của ta một lúc, và khoản ở đúng ranh giới thời gian có thể nằm ngoài sao kê.
     *
     * @param refundDue phần hoàn ghi từ sau lúc này mà cổng chưa làm thì chưa đáng ngờ
     */
    List<UUID> suspects(Instant from, Instant to, Instant refundDue) {
        jdbc.sql("ANALYZE statement_line").update(); // bảng vừa nạp: không có thống kê thì kế hoạch join có thể rất tệ
        // Id của payment bắt đầu bằng giờ tạo, nên lọc theo thời gian chỉ cần khoá chính
        return jdbc.sql("""
                SELECT l.reference FROM statement_line l LEFT JOIN payment p ON p.id = l.reference
                WHERE (p.amount = l.amount AND p.currency = l.currency
                       AND (p.status IN ('RECEIVED', 'SUCCEEDED') AND l.refunded BETWEEN p.refunded AND p.refund_requested
                                AND (l.refunded = p.refund_requested OR p.updated_at > ?)
                            OR p.status IN ('REFUND_PENDING', 'REFUNDED') AND l.refunded = l.amount)) IS NOT TRUE
                UNION ALL
                SELECT p.id FROM payment p WHERE p.id >= ? AND p.id < ? AND p.status IN ('RECEIVED', 'SUCCEEDED', 'REFUND_PENDING', 'REFUNDED')
                                             AND p.amount > 0 -- khoản 0 đồng không gửi sang cổng
                                             AND NOT EXISTS (SELECT 1 FROM statement_line l WHERE l.reference = p.id)""")
                .params(Timestamp.from(refundDue), Ids.firstAt(from), Ids.firstAt(to)).query(UUID.class).list();
    }

    Map<UUID, Ours> ours(Collection<UUID> payments) {
        var found = new HashMap<UUID, Ours>();
        jdbc.sql("SELECT id, order_id, status, amount, currency, updated_at, refunded, refund_requested FROM payment WHERE id = ANY(?)")
                .param(new SqlArrayValue("uuid", payments.toArray()))
                .query(rs -> {
                    UUID id = rs.getObject(1, UUID.class);
                    found.put(id, new Ours(id, rs.getObject(2, UUID.class),
                            new Verdict.Ours(Payment.Status.valueOf(rs.getString(3)), rs.getLong(4), rs.getString(5), rs.getLong(7), rs.getLong(8),
                                    rs.getTimestamp(6).toInstant())));
                });
        return found;
    }

    // ---------- khoản lệch ----------

    /** Gặp lại thì cập nhật; đã đóng mà lệch lại thì mở lại. @return true nếu trước đó chưa có hoặc đã đóng */
    boolean open(Issue i) {
        return jdbc.sql("""
                WITH before AS (SELECT 1 FROM payment_issue WHERE direction = ? AND reference = ? AND resolved_at IS NULL)
                INSERT INTO payment_issue (direction, reference, kind, order_id, our_status, our_amount, our_refunded, gateway_status, gateway_amount,
                                           gateway_refunded, currency)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (direction, reference) DO UPDATE SET kind = excluded.kind, order_id = excluded.order_id, our_status = excluded.our_status,
                    our_amount = excluded.our_amount, our_refunded = excluded.our_refunded, gateway_status = excluded.gateway_status,
                    gateway_amount = excluded.gateway_amount, gateway_refunded = excluded.gateway_refunded, checked_at = now(),
                    found_at = CASE WHEN payment_issue.resolved_at IS NULL THEN payment_issue.found_at ELSE now() END,
                    resolved_at = NULL, resolution = NULL, resolved_by = NULL
                RETURNING NOT EXISTS (SELECT 1 FROM before)""")
                .params(i.direction().name(), i.reference(), i.direction().name(), i.reference(), i.kind().name(), i.orderId(), i.ourStatus(), i.ourAmount(),
                        i.ourRefunded(), i.gatewayStatus(), i.gatewayAmount(), i.gatewayRefunded(), i.currency()).query(Boolean.class).single();
    }

    boolean resolve(Direction direction, UUID reference, String resolution, Long by) {
        return jdbc.sql("""
                UPDATE payment_issue SET resolved_at = now(), checked_at = now(), resolution = ?, resolved_by = ?
                WHERE direction = ? AND reference = ? AND resolved_at IS NULL""").params(resolution, by, direction.name(), reference).update() == 1;
    }

    List<UUID> openReferences(Direction direction) {
        return jdbc.sql("SELECT reference FROM payment_issue WHERE direction = ? AND resolved_at IS NULL").param(direction.name()).query(UUID.class).list();
    }

    Map<Verdict, Long> openByKind() {
        var counts = new HashMap<Verdict, Long>();
        jdbc.sql("SELECT kind, count(*) FROM payment_issue WHERE resolved_at IS NULL GROUP BY kind").query(rs -> {
            counts.put(Verdict.valueOf(rs.getString(1)), rs.getLong(2));
        });
        return counts;
    }

    Optional<Issue> issue(Direction direction, UUID reference) {
        return issues("direction = ? AND reference = ?", direction.name(), reference).stream().findFirst();
    }

    /** Cũ nhất trước, sau con trỏ {@code after}. */
    List<Issue> issues(boolean open, Issue after, int limit) {
        return issues("(resolved_at IS NULL) = ? AND (found_at, reference) > (?, ?) ORDER BY found_at, reference LIMIT ?", open,
                Timestamp.from(after == null ? Instant.EPOCH : after.foundAt()), after == null ? new UUID(0, 0) : after.reference(), limit);
    }

    Optional<Issue> issue(UUID reference) {
        return issues("reference = ?", reference).stream().findFirst();
    }

    private List<Issue> issues(String where, Object... params) {
        return jdbc.sql("""
                SELECT direction, reference, kind, order_id, our_status, our_amount, gateway_status, gateway_amount, currency, found_at, checked_at, resolved_at,
                       resolution, resolved_by, our_refunded, gateway_refunded
                FROM payment_issue WHERE %s""".formatted(where)).params(params)
                .query((rs, i) -> new Issue(Direction.valueOf(rs.getString(1)), rs.getObject(2, UUID.class), Verdict.valueOf(rs.getString(3)),
                        rs.getObject(4, UUID.class), rs.getString(5), rs.getObject(6, Long.class), rs.getObject(15, Long.class), rs.getString(7),
                        rs.getObject(8, Long.class), rs.getObject(16, Long.class), rs.getString(9),
                        rs.getTimestamp(10).toInstant(), rs.getTimestamp(11).toInstant(), instant(rs.getTimestamp(12)), rs.getString(13),
                        rs.getObject(14, Long.class))).list();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
