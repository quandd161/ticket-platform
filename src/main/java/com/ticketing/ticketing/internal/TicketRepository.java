package com.ticketing.ticketing.internal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.ticketing.TicketingApi.OwnedTicket;

@Repository
class TicketRepository {

    record NewTicket(UUID id, UUID orderId, long orderItemId, int serial, long userId, long performanceId, long priceZoneId, Long seatId, String qr) {
    }

    record Ticket(UUID id, long performanceId, long priceZoneId, Long seatId, String status, String qr) {
    }

    /** Trạng thái vé ở cổng. Các trường scan/checkedIn chỉ có khi vé đã dùng. */
    record GateTicket(UUID id, long performanceId, String status, UUID scanId, Instant checkedInAt, String checkedInBy) {
    }

    record CheckIn(UUID ticketId, UUID scanId, Instant at) {
    }

    record Incident(UUID scanId, UUID ticketId, String reason, Instant scannedAt) {
    }

    private final JdbcClient jdbc;

    TicketRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(List<NewTicket> t) {
        jdbc.sql("""
                INSERT INTO ticket (id, order_id, order_item_id, serial, user_id, performance_id, price_zone_id, seat_id, qr)
                SELECT * FROM unnest(?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(array("uuid", t.stream().map(NewTicket::id)), array("uuid", t.stream().map(NewTicket::orderId)),
                        array("bigint", t.stream().map(NewTicket::orderItemId)), array("int", t.stream().map(NewTicket::serial)),
                        array("bigint", t.stream().map(NewTicket::userId)), array("bigint", t.stream().map(NewTicket::performanceId)),
                        array("bigint", t.stream().map(NewTicket::priceZoneId)), array("bigint", t.stream().map(NewTicket::seatId)),
                        array("text", t.stream().map(NewTicket::qr))).update();
    }

    private static SqlArrayValue array(String type, Stream<?> values) {
        return new SqlArrayValue(type, values.toArray());
    }

    List<Ticket> ofOrder(UUID orderId, long userId) {
        return select("order_id = ? AND user_id = ? ORDER BY order_item_id, serial", orderId, userId);
    }

    Optional<Ticket> find(UUID id, long userId) {
        return select("id = ? AND user_id = ?", id, userId).stream().findFirst();
    }

    private List<Ticket> select(String where, Object... params) {
        return jdbc.sql("SELECT id, performance_id, price_zone_id, seat_id, status, qr FROM ticket WHERE " + where).params(params)
                .query((rs, i) -> new Ticket(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getObject(4, Long.class),
                        rs.getString(5), rs.getString(6))).list();
    }

    /** @param gifted vé được tặng: chỉ vào cửa, hoặc trả về cho người đã trả tiền */
    record MyTicket(UUID id, long performanceId, long priceZoneId, Long seatId, String status, boolean gifted) {
    }

    /** Mới nhất trước, không có QR và không có vé đã chuyển cho người khác. */
    List<MyTicket> ofUser(long userId, int limit) {
        return jdbc.sql("""
                SELECT id, performance_id, price_zone_id, seat_id, status, gift_from IS NOT NULL FROM ticket
                WHERE user_id = ? AND status <> 'REISSUED' ORDER BY id DESC LIMIT ?""").params(userId, limit)
                .query((rs, i) -> new MyTicket(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getObject(4, Long.class), rs.getString(5),
                        rs.getBoolean(6))).list();
    }

    // ---------- đổi chủ ----------

    Optional<OwnedTicket> owned(UUID id, long userId) {
        return jdbc.sql("SELECT id, order_id, order_item_id, performance_id, price_zone_id, seat_id, status = 'ISSUED', coalesce(paid_as, id), gift_from FROM ticket WHERE id = ? AND user_id = ?")
                .params(id, userId).query(TicketRepository::ownedTicket).optional();
    }

    /** ISSUED → REISSUED. */
    Optional<OwnedTicket> retire(UUID id, long userId) {
        return jdbc.sql("""
                UPDATE ticket SET status = 'REISSUED' WHERE id = ? AND user_id = ? AND status = 'ISSUED'
                RETURNING id, order_id, order_item_id, performance_id, price_zone_id, seat_id, false, coalesce(paid_as, id), gift_from""")
                .params(id, userId).query(TicketRepository::ownedTicket).optional();
    }

    private static OwnedTicket ownedTicket(ResultSet rs, int row) throws SQLException {
        return new OwnedTicket(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                rs.getObject(6, Long.class), rs.getBoolean(7), rs.getObject(8, UUID.class), rs.getObject(9, Long.class));
    }

    /** Vé mới giữ nguyên đơn gốc, để vẫn truy được chỗ này bán ra lần đầu ở đơn nào. */
    void insertReplacement(UUID id, long userId, String qr, UUID replaces) {
        jdbc.sql("""
                INSERT INTO ticket (id, user_id, qr, replaces, order_id, order_item_id, serial, performance_id, price_zone_id, seat_id)
                SELECT ?, ?, ?, id, order_id, order_item_id, serial, performance_id, price_zone_id, seat_id FROM ticket WHERE id = ?""")
                .params(id, userId, qr, replaces).update();
    }

    /** @param giftFrom null = chủ mới chính là người đã trả tiền */
    void markGift(UUID id, UUID paidAs, Long giftFrom) {
        jdbc.sql("UPDATE ticket SET paid_as = ?, gift_from = ? WHERE id = ?").params(paidAs, giftFrom, id).update();
    }

    boolean hasIncident(UUID ticketId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM gate_incident WHERE ticket_id = ? AND reason = 'REVOKED')").param(ticketId)
                .query(Boolean.class).single();
    }

    // ---------- soát vé ----------

    /** Khoá theo thứ tự id, để hai máy cùng đồng bộ không chờ vòng nhau. */
    List<GateTicket> lockForCheckIn(Collection<UUID> ids) {
        return jdbc.sql("""
                SELECT id, performance_id, status, scan_id, checked_in_at, checked_in_by FROM ticket
                WHERE id = ANY(?) ORDER BY id FOR UPDATE""")
                .param(array("uuid", ids.stream()))
                .query((rs, i) -> new GateTicket(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3), rs.getObject(4, UUID.class),
                        rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant(), rs.getString(6))).list();
    }

    void checkIn(List<CheckIn> c, String device) {
        jdbc.sql("""
                UPDATE ticket t SET status = 'CHECKED_IN', scan_id = s.scan_id, checked_in_at = s.at, checked_in_by = ?
                FROM unnest(?, ?, ?) AS s(ticket_id, scan_id, at) WHERE t.id = s.ticket_id AND t.status = 'ISSUED'""")
                .params(device, array("uuid", c.stream().map(CheckIn::ticketId)), array("uuid", c.stream().map(CheckIn::scanId)),
                        array("timestamptz", c.stream().map(x -> Timestamp.from(x.at())))).update();
    }

    /** @return số sự cố mới; gửi lại cùng lượt quét thì không tính thêm */
    int recordIncidents(List<Incident> c, long performanceId, String device) {
        return jdbc.sql("""
                INSERT INTO gate_incident (scan_id, ticket_id, reason, scanned_at, performance_id, device)
                SELECT s.*, ?, ? FROM unnest(?, ?, ?, ?) AS s ON CONFLICT DO NOTHING""")
                .params(performanceId, device, array("uuid", c.stream().map(Incident::scanId)), array("uuid", c.stream().map(Incident::ticketId)),
                        array("text", c.stream().map(Incident::reason)),
                        array("timestamptz", c.stream().map(x -> Timestamp.from(x.scannedAt())))).update();
    }

    /** Vé không còn vào cửa được. checkedIn chỉ có khi vé đã dùng; không có thì vé bị thu hồi hoặc đã đổi chủ. */
    record ClosedTicket(UUID id, Instant checkedInAt, String checkedInBy) {
    }

    /**
     * Mốc cho lần hỏi sau. Transaction nào lúc này chưa thấy được thì có mã từ xmin trở lên, nên hỏi từ đó là không sót, chỉ có thể trùng.
     * Mã chỉ có nghĩa trong một dòng lịch sử của DB, nên mốc kèm timeline: bản sao lên làm chủ thì timeline đổi.
     */
    String gateCursor() {
        return jdbc.sql("SELECT left(pg_walfile_name(pg_current_wal_lsn()), 8) || '-' || pg_snapshot_xmin(pg_current_snapshot())").query(String.class).single();
    }

    /** @param sinceXid null = tất cả */
    List<ClosedTicket> closed(long performanceId, Long sinceXid) {
        var sql = "SELECT id, checked_in_at, checked_in_by FROM ticket WHERE performance_id = ? AND status <> 'ISSUED'";
        var query = sinceXid == null ? jdbc.sql(sql).param(performanceId)
                : jdbc.sql(sql + " AND closed_in >= CAST(? AS xid8)").params(performanceId, sinceXid.toString());
        return query.query((rs, i) -> new ClosedTicket(rs.getObject(1, UUID.class), rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant(),
                rs.getString(3))).list();
    }

    /** ISSUED → VOID. */
    boolean revoke(UUID id) {
        return jdbc.sql("UPDATE ticket SET status = 'VOID' WHERE id = ? AND status = 'ISSUED'").param(id).update() == 1;
    }

    boolean giveUp(UUID id, long userId) {
        return jdbc.sql("UPDATE ticket SET status = 'VOID' WHERE id = ? AND user_id = ? AND status = 'ISSUED'").params(id, userId).update() == 1;
    }

    void revokeOrders(Collection<UUID> orderIds) {
        jdbc.sql("UPDATE ticket SET status = 'VOID' WHERE order_id = ANY(?) AND status = 'ISSUED'").param(array("uuid", orderIds.stream())).update();
    }

    int revokeAll(long performanceId) {
        return jdbc.sql("UPDATE ticket SET status = 'VOID' WHERE performance_id = ? AND status = 'ISSUED'").param(performanceId).update();
    }

    List<Long> holders(long performanceId) {
        return jdbc.sql("SELECT DISTINCT user_id FROM ticket WHERE performance_id = ? AND status = 'ISSUED' ORDER BY user_id").param(performanceId)
                .query(Long.class).list();
    }

    List<Long> revokedGiftHolders(long performanceId) {
        return jdbc.sql("SELECT DISTINCT user_id FROM ticket WHERE performance_id = ? AND gift_from IS NOT NULL AND status = 'VOID' ORDER BY user_id")
                .param(performanceId).query(Long.class).list();
    }

    Optional<Long> performanceOf(UUID id) {
        return jdbc.sql("SELECT performance_id FROM ticket WHERE id = ?").param(id).query(Long.class).optional();
    }

    Optional<String> status(UUID id) {
        return jdbc.sql("SELECT status FROM ticket WHERE id = ?").param(id).query(String.class).optional();
    }

    /** @param issued không tính mã đã đổi chủ: mỗi chỗ chỉ đếm một lần */
    record GateReport(long performanceId, long issued, long checkedIn, long revoked, long reissued,
            List<ReportedIncident> incidents) {
    }

    record ReportedIncident(UUID scanId, UUID ticketId, String device, String reason, Instant scannedAt) {
    }

    GateReport report(long performanceId) {
        var incidents = jdbc.sql("""
                SELECT scan_id, ticket_id, device, reason, scanned_at FROM gate_incident WHERE performance_id = ?
                ORDER BY recorded_at DESC LIMIT 1000""").param(performanceId)
                .query((rs, i) -> new ReportedIncident(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4),
                        rs.getTimestamp(5).toInstant())).list();
        return jdbc.sql("""
                SELECT count(*) FILTER (WHERE status <> 'REISSUED'), count(*) FILTER (WHERE status = 'CHECKED_IN'),
                       count(*) FILTER (WHERE status = 'VOID'), count(*) FILTER (WHERE status = 'REISSUED')
                FROM ticket WHERE performance_id = ?""").param(performanceId)
                .query((rs, i) -> new GateReport(performanceId, rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), incidents)).single();
    }
}
