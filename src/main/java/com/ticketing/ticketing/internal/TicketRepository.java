package com.ticketing.ticketing.internal;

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

    List<UUID> revoked(long performanceId) {
        return jdbc.sql("SELECT id FROM ticket WHERE performance_id = ? AND status = 'VOID'").param(performanceId).query(UUID.class).list();
    }

    /** ISSUED → VOID. */
    boolean revoke(UUID id) {
        return jdbc.sql("UPDATE ticket SET status = 'VOID' WHERE id = ? AND status = 'ISSUED'").param(id).update() == 1;
    }

    Optional<String> status(UUID id) {
        return jdbc.sql("SELECT status FROM ticket WHERE id = ?").param(id).query(String.class).optional();
    }

    record GateReport(long performanceId, long issued, long checkedIn, long revoked, List<ReportedIncident> incidents) {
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
                SELECT count(*), count(*) FILTER (WHERE status = 'CHECKED_IN'), count(*) FILTER (WHERE status = 'VOID')
                FROM ticket WHERE performance_id = ?""").param(performanceId)
                .query((rs, i) -> new GateReport(performanceId, rs.getLong(1), rs.getLong(2), rs.getLong(3), incidents)).single();
    }
}
