package com.ticketing.payment.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.payment.PaymentTarget;
import com.ticketing.payment.PaymentTarget.Kind;
import com.ticketing.payment.internal.Payment.Status;

@Repository
class PaymentRepository {

    private static final String SELECT = """
            SELECT id, order_id, provider_txn_id, amount, currency, status, redirect_url, created_at, kind
            FROM payment WHERE %s""";

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insertInitiated(UUID id, PaymentTarget.Kind kind, UUID orderId, long amount, String currency) {
        jdbc.sql("""
                INSERT INTO payment (id, kind, order_id, provider, amount, currency, status)
                VALUES (?, ?, ?, ?, ?, ?, 'INITIATED')""")
                .params(id, kind.name(), orderId, GatewayClient.PROVIDER, amount, currency).update();
    }

    void saveTransaction(UUID id, String providerTxnId, String redirectUrl) {
        jdbc.sql("UPDATE payment SET provider_txn_id = ?, redirect_url = ?, updated_at = now() WHERE id = ?")
                .params(providerTxnId, redirectUrl, id).update();
    }

    Optional<Payment> find(UUID id) {
        return select("id = ?", id).stream().findFirst();
    }

    Optional<Payment> findOpen(UUID orderId) {
        return select("order_id = ? AND status = 'INITIATED'", orderId).stream().findFirst();
    }

    /** Khoá mọi payment của đơn, để hai kết quả của cùng một đơn được xử lý lần lượt. */
    List<Payment> lockAllOfOrder(UUID orderId) {
        return select("order_id = ? ORDER BY id FOR UPDATE", orderId);
    }

    /** Payment chưa xong, cũ hơn {@code before}, sau con trỏ {@code after} (null = từ đầu). */
    List<Payment> unfinished(Status status, Instant before, Payment after, int limit) {
        return select("status = ? AND created_at < ? AND (created_at, id) > (?, ?) ORDER BY created_at, id LIMIT ?",
                status.name(), Timestamp.from(before),
                Timestamp.from(after == null ? Instant.EPOCH : after.createdAt()), after == null ? new UUID(0, 0) : after.id(),
                limit);
    }

    private List<Payment> select(String where, Object... params) {
        return jdbc.sql(SELECT.formatted(where)).params(params)
                .query((rs, i) -> new Payment(rs.getObject(1, UUID.class), Kind.valueOf(rs.getString(9)), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getLong(4), rs.getString(5), Status.valueOf(rs.getString(6)), rs.getString(7),
                        rs.getTimestamp(8).toInstant()))
                .list();
    }

    /** CAS. @return true nếu chính lời gọi này chuyển trạng thái. */
    boolean transition(UUID id, Collection<Status> from, Status to, String refundReason) {
        return jdbc.sql("""
                UPDATE payment SET status = ?, refund_reason = coalesce(?::text, refund_reason), updated_at = now()
                WHERE id = ? AND status = ANY(?)""")
                .params(to.name(), refundReason, id, new SqlArrayValue("text", from.stream().map(Status::name).toArray()))
                .update() == 1;
    }

    /**
     * Khử trùng webhook. Ghi trong cùng transaction với việc xử lý: xử lý hỏng thì dòng này cũng mất và lần gửi lại được
     * xử lý; bản trùng chạy song song phải chờ bản đầu commit.
     *
     * @return false nếu event đã được xử lý
     */
    boolean recordEvent(String eventId, String payload) {
        return jdbc.sql("""
                INSERT INTO payment_webhook_event (provider, provider_event_id, payload, processed_at)
                VALUES (?, ?, ?::jsonb, now()) ON CONFLICT DO NOTHING""")
                .params(GatewayClient.PROVIDER, eventId, payload).update() == 1;
    }
}
