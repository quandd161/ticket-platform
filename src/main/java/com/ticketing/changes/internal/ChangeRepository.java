package com.ticketing.changes.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class ChangeRepository {

    enum Kind {
        CANCELLED, RESCHEDULED
    }

    /** @param doneAt null = còn vé, tiền hoặc thư chưa xử lý */
    record Change(long id, long performanceId, Kind kind, String reason, Instant oldStartsAt, Instant newStartsAt, long madeBy, Instant createdAt, Instant doneAt) {
    }

    record Window(long performanceId, Instant closesAt, int feePercent) {
    }

    /** @param amount tiền trả lại, đã trừ {@code fee} */
    record Return(UUID ticketId, long userId, long performanceId, UUID holdId, Long seatId, Long gaInventoryId, long amount, long fee, String currency) {
    }

    private final JdbcClient jdbc;

    ChangeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- huỷ, dời ----------

    Change insert(Kind kind, long performanceId, String reason, Instant oldStartsAt, Instant newStartsAt, long madeBy, Instant now) {
        long id = jdbc.sql("""
                INSERT INTO performance_change (performance_id, kind, reason, old_starts_at, new_starts_at, made_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING id""").params(performanceId, kind.name(), reason, Timestamp.from(oldStartsAt), newStartsAt == null ? null : Timestamp.from(newStartsAt),
                        madeBy, Timestamp.from(now)).query(Long.class).single();
        return changes("id = ?", id).getFirst();
    }

    Optional<Change> cancellation(long performanceId) {
        return changes("performance_id = ? AND kind = 'CANCELLED'", performanceId).stream().findFirst();
    }

    List<Change> ofPerformance(long performanceId) {
        return changes("performance_id = ? ORDER BY id", performanceId);
    }

    List<Change> open() {
        return changes("done_at IS NULL ORDER BY id");
    }

    void done(long id, Instant now) {
        jdbc.sql("UPDATE performance_change SET done_at = ? WHERE id = ? AND done_at IS NULL").params(Timestamp.from(now), id).update();
    }

    private List<Change> changes(String where, Object... params) {
        return jdbc.sql("SELECT id, performance_id, kind, reason, old_starts_at, new_starts_at, made_by, created_at, done_at FROM performance_change WHERE " + where)
                .params(params)
                .query((rs, i) -> new Change(rs.getLong(1), rs.getLong(2), Kind.valueOf(rs.getString(3)), rs.getString(4), rs.getTimestamp(5).toInstant(),
                        instant(rs.getTimestamp(6)), rs.getLong(7), rs.getTimestamp(8).toInstant(), instant(rs.getTimestamp(9)))).list();
    }

    // ---------- trả vé ----------

    void save(Window w) {
        jdbc.sql("""
                INSERT INTO refund_window (performance_id, closes_at, fee_percent) VALUES (?, ?, ?)
                ON CONFLICT (performance_id) DO UPDATE SET closes_at = excluded.closes_at, fee_percent = excluded.fee_percent""")
                .params(w.performanceId(), Timestamp.from(w.closesAt()), w.feePercent()).update();
    }

    Optional<Window> window(long performanceId) {
        return jdbc.sql("SELECT closes_at, fee_percent FROM refund_window WHERE performance_id = ?").param(performanceId)
                .query((rs, i) -> new Window(performanceId, rs.getTimestamp(1).toInstant(), rs.getInt(2))).optional();
    }

    void insert(Return r) {
        jdbc.sql("""
                INSERT INTO ticket_return (ticket_id, user_id, performance_id, hold_id, seat_id, ga_inventory_id, amount, fee, currency)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(r.ticketId(), r.userId(), r.performanceId(), r.holdId(), r.seatId(), r.gaInventoryId(), r.amount(), r.fee(), r.currency()).update();
    }

    Optional<Return> returnOf(UUID ticketId, long userId) {
        return returns("SELECT %s FROM ticket_return WHERE ticket_id = ? AND user_id = ?", ticketId, userId);
    }

    /** Nhận việc trả một vé về kho, trong transaction của bên gọi. Rỗng nếu đã có người làm. */
    Optional<Return> takeForRestock(UUID ticketId, Instant now) {
        return returns("UPDATE ticket_return SET restocked_at = ? WHERE ticket_id = ? AND restocked_at IS NULL RETURNING %s", Timestamp.from(now), ticketId);
    }

    private Optional<Return> returns(String sql, Object... params) {
        return jdbc.sql(sql.formatted("ticket_id, user_id, performance_id, hold_id, seat_id, ga_inventory_id, amount, fee, currency")).params(params)
                .query((rs, i) -> new Return(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getObject(4, UUID.class), rs.getObject(5, Long.class),
                        rs.getObject(6, Long.class), rs.getLong(7), rs.getLong(8), rs.getString(9))).optional();
    }

    List<UUID> notRestocked(Instant before, int limit) {
        return jdbc.sql("SELECT ticket_id FROM ticket_return WHERE restocked_at IS NULL AND created_at < ? ORDER BY created_at LIMIT ?")
                .params(Timestamp.from(before), limit).query(UUID.class).list();
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
