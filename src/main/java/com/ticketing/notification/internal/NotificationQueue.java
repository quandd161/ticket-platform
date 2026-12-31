package com.ticketing.notification.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.notification.Notifications;
import com.ticketing.shared.Ids;

/** Hàng đợi ở Postgres. {@code send_at} vừa là lịch gửi, vừa là lúc được thử lại. */
@Repository
class NotificationQueue implements Notifications {

    record Claimed(UUID id, long userId, String subject, String body, int attempts, Instant expiresAt) {
    }

    private final JdbcClient jdbc;

    NotificationQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(Collection<Message> messages) {
        if (messages.isEmpty()) {
            return;
        }
        List<Message> m = List.copyOf(messages);
        jdbc.sql("""
                INSERT INTO notification (id, user_id, priority, dedup_key, subject, body, send_at, expires_at)
                SELECT * FROM unnest(?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (dedup_key) DO NOTHING""")
                .params(array("uuid", m.stream().map(x -> Ids.uuidV7())), array("bigint", m.stream().map(Message::userId)),
                        array("smallint", m.stream().map(x -> x.priority().ordinal())), array("text", m.stream().map(Message::dedupKey)),
                        array("text", m.stream().map(Message::subject)), array("text", m.stream().map(Message::body)),
                        array("timestamptz", m.stream().map(x -> Timestamp.from(x.sendAt()))),
                        array("timestamptz", m.stream().map(x -> x.expiresAt() == null ? null : Timestamp.from(x.expiresAt()))))
                .update();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void dropSaleReminders(Collection<Long> salePhaseIds) {
        for (long phase : salePhaseIds) {
            jdbc.sql("DELETE FROM notification WHERE status = 'PENDING' AND starts_with(dedup_key, ?)").param(ReminderService.remindersOf(phase)).update();
        }
    }

    /** Lấy mọi lời nhắc của đợt này ra khỏi hàng, cả cái đã gửi, để đặt lại theo giờ khác. @return người đã đặt nhắc */
    List<Long> takeSaleReminders(long salePhaseId) {
        return jdbc.sql("DELETE FROM notification WHERE starts_with(dedup_key, ?) RETURNING user_id").param(ReminderService.remindersOf(salePhaseId))
                .query(Long.class).list();
    }

    private static SqlArrayValue array(String type, java.util.stream.Stream<?> values) {
        return new SqlArrayValue(type, values.toArray());
    }

    /** Bỏ thông báo chưa gửi. */
    void cancel(String dedupKey) {
        jdbc.sql("DELETE FROM notification WHERE dedup_key = ? AND status = 'PENDING'").param(dedupKey).update();
    }

    /**
     * Nhận việc: lùi {@code send_at} tới hết hạn thuê rồi commit, nên lúc gọi nhà cung cấp không giữ lock hay connection nào, và app chết
     * giữa chừng thì việc tự quay lại hàng. Hỏi từng mức ưu tiên một: ORDER BY cả hai mức sẽ phải lướt qua mọi thông báo hẹn giờ của mức trên.
     */
    List<Claimed> claim(Priority priority, Instant now, Instant leaseUntil, int limit) {
        return jdbc.sql("""
                UPDATE notification SET attempts = attempts + 1, send_at = ?
                WHERE id = ANY(ARRAY(SELECT id FROM notification WHERE status = 'PENDING' AND priority = ? AND send_at <= ?
                                     ORDER BY send_at LIMIT ? FOR UPDATE SKIP LOCKED))
                RETURNING id, user_id, subject, body, attempts, expires_at""")
                .params(Timestamp.from(leaseUntil), priority.ordinal(), Timestamp.from(now), limit)
                .query((rs, i) -> new Claimed(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                        rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant()))
                .list();
    }

    void finish(Collection<UUID> ids, String status, String error) {
        if (!ids.isEmpty()) {
            jdbc.sql("""
                    UPDATE notification SET status = ?, last_error = ?, sent_at = CASE WHEN ? = 'SENT' THEN now() END
                    WHERE id = ANY(?) AND status = 'PENDING'""")
                    .params(status, error, status, new SqlArrayValue("uuid", ids.toArray())).update();
        }
    }

    /** Id chứa giờ tạo nên lọc bằng khoá chính. @return số dòng đã xoá */
    int deleteFinished(Instant createdBefore, int limit) {
        return jdbc.sql("""
                DELETE FROM notification WHERE id = ANY(ARRAY(SELECT id FROM notification WHERE id < ? AND status <> 'PENDING' ORDER BY id LIMIT ?))""")
                .params(Ids.firstAt(createdBefore), limit).update();
    }

    void retryAt(UUID id, Instant at, String error) {
        jdbc.sql("UPDATE notification SET send_at = ?, last_error = ? WHERE id = ? AND status = 'PENDING'")
                .params(Timestamp.from(at), error, id).update();
    }
}
