package com.ticketing.transfer.internal;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class TransferRepository {

    enum Status {
        PENDING, ACCEPTED, DECLINED, WITHDRAWN
    }

    /** @param newTicketId vé của người nhận, khi {@code ACCEPTED} */
    record Transfer(UUID id, UUID ticketId, long performanceId, long fromUser, long toUser, Status status, UUID newTicketId) {
    }

    private static final String COLUMNS = "id, ticket_id, performance_id, from_user, to_user, status, new_ticket_id";

    private final JdbcClient jdbc;

    TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(Transfer t) {
        jdbc.sql("INSERT INTO ticket_transfer (id, ticket_id, performance_id, from_user, to_user) VALUES (?, ?, ?, ?, ?)")
                .params(t.id(), t.ticketId(), t.performanceId(), t.fromUser(), t.toUser()).update();
    }

    Optional<Transfer> find(UUID id) {
        return select("id = ?", id).stream().findFirst();
    }

    /** Khoá dòng, để nhận, từ chối và rút lại không cùng thành công. */
    Optional<Transfer> lock(UUID id) {
        return select("id = ? FOR UPDATE", id).stream().findFirst();
    }

    Optional<Transfer> pendingOf(UUID ticketId) {
        return select("ticket_id = ? AND status = 'PENDING'", ticketId).stream().findFirst();
    }

    /** Của người gửi lẫn người nhận, mới nhất trước. */
    List<Transfer> of(long userId, int limit) {
        return select("from_user = ? OR to_user = ? ORDER BY id DESC LIMIT ?", userId, userId, limit);
    }

    /** PENDING → {@code to}. */
    boolean close(UUID id, Status to, UUID newTicketId) {
        return jdbc.sql("UPDATE ticket_transfer SET status = ?, new_ticket_id = ?, updated_at = now() WHERE id = ? AND status = 'PENDING'")
                .params(to.name(), newTicketId, id).update() == 1;
    }

    private List<Transfer> select(String where, Object... params) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ticket_transfer WHERE " + where).params(params)
                .query((rs, i) -> new Transfer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                        Status.valueOf(rs.getString(6)), rs.getObject(7, UUID.class))).list();
    }
}
