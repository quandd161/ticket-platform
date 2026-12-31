package com.ticketing.payment.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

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

    // ---------- hoàn tiền của khoản đã nhận ----------

    /** Một lệnh hoàn. {@code id} là mã tham chiếu gửi sang cổng. */
    record Refund(UUID id, UUID paymentId, long userId, long amount, String reason, Instant createdAt) {
    }

    /** @param refundable phần chưa có lệnh hoàn */
    record Accepted(UUID paymentId, UUID orderId, long refundable) {
    }

    /** Khoá khoản tiền đã nhận của các đơn. Theo thứ tự id, để hai lô chồng nhau không chờ vòng. */
    List<Accepted> lockAccepted(Collection<UUID> orderIds) {
        return jdbc.sql("SELECT id, order_id, amount - refund_requested FROM payment WHERE order_id = ANY(?) AND status = 'SUCCEEDED' ORDER BY id FOR UPDATE")
                .param(new SqlArrayValue("uuid", orderIds.toArray()))
                .query((rs, i) -> new Accepted(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3))).list();
    }

    /** Dòng payment phải đang bị khoá, và mỗi payment có tối đa một lệnh trong {@code r}. */
    void requestRefunds(List<Refund> r) {
        jdbc.sql("""
                WITH r AS (INSERT INTO refund (id, payment_id, user_id, amount, reason, created_at)
                           SELECT * FROM unnest(?, ?, ?, ?, ?, ?) RETURNING payment_id, amount)
                UPDATE payment p SET refund_requested = p.refund_requested + r.amount, updated_at = now() FROM r WHERE p.id = r.payment_id""")
                .params(array("uuid", r, Refund::id), array("uuid", r, Refund::paymentId), array("bigint", r, Refund::userId),
                        array("bigint", r, Refund::amount), array("text", r, Refund::reason), array("timestamptz", r, x -> Timestamp.from(x.createdAt())))
                .update();
    }

    /** Khoản 0 đồng (voucher giảm hết) thì không có gì để gửi sang cổng. */
    void markFreeAsRefunded(Collection<UUID> paymentIds) {
        jdbc.sql("UPDATE payment SET status = 'REFUNDED', updated_at = now() WHERE id = ANY(?) AND status = 'SUCCEEDED' AND amount = 0")
                .param(new SqlArrayValue("uuid", paymentIds.toArray())).update();
    }

    List<Refund> pendingRefunds(Refund after, int limit) {
        return refunds("status = 'PENDING' AND (created_at, id) > (?, ?) ORDER BY created_at, id LIMIT ?",
                Timestamp.from(after == null ? Instant.EPOCH : after.createdAt()), after == null ? new UUID(0, 0) : after.id(), limit);
    }

    List<Refund> refundsOf(UUID paymentId) {
        return refunds("payment_id = ? ORDER BY created_at, id", paymentId);
    }

    private List<Refund> refunds(String where, Object... params) {
        return jdbc.sql("SELECT id, payment_id, user_id, amount, reason, created_at FROM refund WHERE " + where).params(params)
                .query((rs, i) -> new Refund(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3), rs.getLong(4), rs.getString(5),
                        rs.getTimestamp(6).toInstant())).list();
    }

    /** PENDING → DONE; hoàn đủ thì payment thành REFUNDED. @return false nếu lệnh này đã được ghi nhận trước đó */
    boolean refundSent(Refund r) {
        // Khoản tiền trước, lệnh hoàn sau, như lúc ghi lệnh: ngược lại thì deadlock với bản trả vé gửi trùng, đang giữ khoản tiền và chờ dòng lệnh này.
        jdbc.sql("SELECT id FROM payment WHERE id = ? FOR UPDATE").param(r.paymentId()).query(UUID.class).single();
        if (jdbc.sql("UPDATE refund SET status = 'DONE', done_at = now() WHERE id = ? AND status = 'PENDING'").param(r.id()).update() == 0) {
            return false;
        }
        jdbc.sql("""
                UPDATE payment SET refunded = refunded + ?, status = CASE WHEN refunded + ? = amount THEN 'REFUNDED' ELSE status END, updated_at = now()
                WHERE id = ?""").params(r.amount(), r.amount(), r.paymentId()).update();
        return true;
    }

    boolean isRefundSent(UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM refund WHERE id = ? AND status = 'DONE')").param(id).query(Boolean.class).single();
    }

    private static <T> SqlArrayValue array(String type, List<T> rows, Function<T, ?> column) {
        return new SqlArrayValue(type, rows.stream().map(column).toArray());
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
