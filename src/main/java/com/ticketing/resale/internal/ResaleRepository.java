package com.ticketing.resale.internal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

@Repository
class ResaleRepository {

    record Listing(UUID id, UUID ticketId, long sellerId, long performanceId, long priceZoneId, Long seatId, long price, String currency, String status,
            Instant closesAt) {
    }

    /** RESERVED → PAYING → PAID. Trả tiền hỏng thì PAYING → RESERVED, để trả lại được. Kết thúc khác: EXPIRED, CANCELLED; PAID → REFUNDED khi suất diễn bị huỷ. */
    enum Status {
        RESERVED, PAYING, PAID, EXPIRED, CANCELLED, REFUNDED
    }

    /** @param newTicketId vé của người mua, khi {@code PAID} hoặc {@code REFUNDED} */
    record ResaleOrder(UUID id, UUID listingId, long buyerId, long performanceId, long price, String currency, Status status, Instant expiresAt,
            UUID newTicketId) {
    }

    record Payout(UUID orderId, long sellerId, long amount, String currency, String status, Instant dueAt) {
    }

    private static final String LISTING = "id, ticket_id, seller_id, performance_id, price_zone_id, seat_id, price, currency, status, closes_at";
    private static final String ORDER = "id, listing_id, buyer_id, performance_id, price, currency, status, expires_at, new_ticket_id";
    private static final String PAYOUT = "order_id, seller_id, amount, currency, status, due_at";

    private final JdbcClient jdbc;

    ResaleRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ---------- tin đăng ----------

    void insert(Listing l) {
        jdbc.sql("""
                INSERT INTO resale_listing (id, ticket_id, seller_id, performance_id, price_zone_id, seat_id, price, currency, closes_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(l.id(), l.ticketId(), l.sellerId(), l.performanceId(), l.priceZoneId(), l.seatId(), l.price(), l.currency(),
                        Timestamp.from(l.closesAt())).update();
    }

    Optional<Listing> listing(UUID id) {
        return listings("id = ?", id).stream().findFirst();
    }

    /** Tin chưa huỷ của vé này. */
    Optional<Listing> listingOfTicket(UUID ticketId) {
        return listings("ticket_id = ? AND status <> 'CANCELLED'", ticketId).stream().findFirst();
    }

    /** Luôn theo một khu giá: thêm lựa chọn "mọi khu" vào điều kiện thì Postgres bỏ index và sắp xếp lại cả chợ ở mỗi lần xem. */
    List<Listing> market(long performanceId, long priceZoneId, Instant now, int limit) {
        return listings("performance_id = ? AND price_zone_id = ? AND status = 'ACTIVE' AND closes_at > ? ORDER BY price, id LIMIT ?",
                performanceId, priceZoneId, Timestamp.from(now), limit);
    }

    List<Listing> ofSeller(long sellerId) {
        return listings("seller_id = ? ORDER BY id DESC LIMIT 100", sellerId);
    }

    boolean hasOpenListings(long performanceId, Instant now) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM resale_listing WHERE performance_id = ? AND status = 'ACTIVE' AND closes_at > ?)")
                .params(performanceId, Timestamp.from(now)).query(Boolean.class).single();
    }

    private List<Listing> listings(String where, Object... params) {
        return jdbc.sql("SELECT " + LISTING + " FROM resale_listing WHERE " + where).params(params).query(ResaleRepository::listing).list();
    }

    /** ACTIVE → RESERVED cho đúng tin này. */
    Optional<Listing> reserve(UUID listingId, Instant now) {
        return jdbc.sql("UPDATE resale_listing SET status = 'RESERVED', updated_at = now() WHERE id = ? AND status = 'ACTIVE' AND closes_at > ? RETURNING "
                + LISTING).params(listingId, Timestamp.from(now)).query(ResaleRepository::listing).optional();
    }

    /**
     * ACTIVE → RESERVED cho tin rẻ nhất chưa ai đang lấy. SKIP LOCKED: hai người mua cùng lúc nhận hai vé khác nhau thay vì tranh một vé rồi một
     * người phải làm lại. Đổi lại, người tới sau có thể nhận tin rẻ nhì dù người trước rốt cuộc không lấy.
     */
    Optional<Listing> reserveCheapest(long performanceId, long priceZoneId, long maxPrice, long buyerId, Instant now) {
        return jdbc.sql("""
                UPDATE resale_listing SET status = 'RESERVED', updated_at = now() WHERE id = (
                    SELECT id FROM resale_listing WHERE performance_id = ? AND price_zone_id = ? AND status = 'ACTIVE' AND price <= ? AND seller_id <> ?
                           AND closes_at > ?
                    ORDER BY price, id LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING\s""" + LISTING).params(performanceId, priceZoneId, maxPrice, buyerId, Timestamp.from(now)).query(ResaleRepository::listing).optional();
    }

    boolean moveListing(UUID id, String from, String to) {
        return jdbc.sql("UPDATE resale_listing SET status = ?, updated_at = now() WHERE id = ? AND status = ?").params(to, id, from).update() == 1;
    }

    private static Listing listing(ResultSet rs, int row) throws SQLException {
        return new Listing(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getObject(6, Long.class),
                rs.getLong(7), rs.getString(8), rs.getString(9), rs.getTimestamp(10).toInstant());
    }

    // ---------- số vé mỗi người mua ----------

    /** @return false nếu đã đủ {@code limit}. Khoá dòng quota tới hết transaction trong cả trường hợp bị từ chối. */
    boolean takeQuota(long userId, long performanceId, int limit) {
        return jdbc.sql("""
                INSERT INTO resale_quota AS q (user_id, performance_id, quantity) VALUES (?, ?, 1)
                ON CONFLICT (user_id, performance_id) DO UPDATE SET quantity = q.quantity + 1 WHERE q.quantity < ?""")
                .params(userId, performanceId, limit).update() == 1;
    }

    void returnQuota(long userId, long performanceId) {
        jdbc.sql("UPDATE resale_quota SET quantity = quantity - 1 WHERE user_id = ? AND performance_id = ?").params(userId, performanceId).update();
    }

    // ---------- đơn ----------

    void insert(ResaleOrder o, String idempotencyKey) {
        jdbc.sql("""
                INSERT INTO resale_order (id, listing_id, buyer_id, performance_id, price, currency, idempotency_key, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(o.id(), o.listingId(), o.buyerId(), o.performanceId(), o.price(), o.currency(), idempotencyKey, Timestamp.from(o.expiresAt())).update();
    }

    Optional<ResaleOrder> order(UUID id) {
        return orders("id = ?", id).stream().findFirst();
    }

    /** Khoá đơn: tiền về, huỷ và hết hạn của cùng một đơn chạy lần lượt. */
    Optional<ResaleOrder> lockOrder(UUID id) {
        return orders("id = ? FOR UPDATE", id).stream().findFirst();
    }

    Optional<ResaleOrder> orderByKey(long buyerId, String idempotencyKey) {
        return orders("buyer_id = ? AND idempotency_key = ?", buyerId, idempotencyKey).stream().findFirst();
    }

    /** Vé này do ai đó mua lại với giá bao nhiêu; rỗng nếu là vé mua lần đầu. */
    Optional<ResaleOrder> purchaseOf(UUID ticketId) {
        return orders("new_ticket_id = ?", ticketId).stream().findFirst();
    }

    List<UUID> overdue(Status status, Instant expiredBefore, int limit) {
        return jdbc.sql("SELECT id FROM resale_order WHERE status = ? AND status IN ('RESERVED', 'PAYING') AND expires_at < ? ORDER BY expires_at LIMIT ?")
                .params(status.name(), Timestamp.from(expiredBefore), limit).query(UUID.class).list();
    }

    private List<ResaleOrder> orders(String where, Object... params) {
        return jdbc.sql("SELECT " + ORDER + " FROM resale_order WHERE " + where).params(params)
                .query((rs, i) -> new ResaleOrder(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                        rs.getString(6), Status.valueOf(rs.getString(7)), rs.getTimestamp(8).toInstant(), rs.getObject(9, UUID.class))).list();
    }

    boolean moveOrder(UUID id, Collection<Status> from, Status to) {
        return jdbc.sql("UPDATE resale_order SET status = ?, updated_at = now() WHERE id = ? AND status = ANY(?)")
                .params(to.name(), id, new SqlArrayValue("text", from.stream().map(Status::name).toArray())).update() == 1;
    }

    /** RESERVED → PAYING, chỉ khi chưa hết hạn. */
    boolean startPaying(UUID id, Instant now) {
        return jdbc.sql("UPDATE resale_order SET status = 'PAYING', updated_at = now() WHERE id = ? AND status = 'RESERVED' AND expires_at > ?")
                .params(id, Timestamp.from(now)).update() == 1;
    }

    void paid(UUID id, UUID newTicketId) {
        jdbc.sql("UPDATE resale_order SET status = 'PAID', new_ticket_id = ?, updated_at = now() WHERE id = ?").params(newTicketId, id).update();
    }

    // ---------- trả tiền người bán ----------

    void insert(Payout p) {
        jdbc.sql("INSERT INTO resale_payout (order_id, seller_id, amount, currency, due_at) VALUES (?, ?, ?, ?, ?)")
                .params(p.orderId(), p.sellerId(), p.amount(), p.currency(), Timestamp.from(p.dueAt())).update();
    }

    /** Sau con trỏ {@code after}, để khoản đang lỗi ở đầu hàng không chặn các khoản sau. */
    List<Payout> duePayouts(Instant now, Payout after, int limit) {
        return payouts("status IN ('PENDING', 'APPROVED') AND due_at <= ? AND (due_at, order_id) > (?, ?) ORDER BY due_at, order_id LIMIT ?",
                Timestamp.from(now), Timestamp.from(after == null ? Instant.EPOCH : after.dueAt()), after == null ? new UUID(0, 0) : after.orderId(), limit);
    }

    Optional<Payout> payout(UUID orderId) {
        return payouts("order_id = ?", orderId).stream().findFirst();
    }

    private List<Payout> payouts(String where, Object... params) {
        return jdbc.sql("SELECT " + PAYOUT + " FROM resale_payout WHERE " + where).params(params).query(ResaleRepository::payout).list();
    }

    private static Payout payout(ResultSet rs, int row) throws SQLException {
        return new Payout(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant());
    }

    boolean movePayout(UUID orderId, String from, String to) {
        return jdbc.sql("UPDATE resale_payout SET status = ?, updated_at = now() WHERE order_id = ? AND status = ?").params(to, orderId, from).update() == 1;
    }

    // ---------- huỷ, dời suất diễn (ADR-0026) ----------

    void moveClosing(long performanceId, Instant closesAt) {
        jdbc.sql("UPDATE resale_listing SET closes_at = ?, updated_at = now() WHERE performance_id = ? AND status IN ('ACTIVE', 'RESERVED') AND closes_at <> ?")
                .params(Timestamp.from(closesAt), performanceId, Timestamp.from(closesAt)).update();
    }

    void movePayoutsDue(long performanceId, Instant dueAt) {
        jdbc.sql("""
                UPDATE resale_payout y SET due_at = ?, updated_at = now() FROM resale_order o
                WHERE o.id = y.order_id AND o.performance_id = ? AND y.status IN ('PENDING', 'WITHHELD', 'APPROVED') AND y.due_at <> ?""")
                .params(Timestamp.from(dueAt), performanceId, Timestamp.from(dueAt)).update();
    }

    List<UUID> ordersOf(long performanceId, Status status, int limit) {
        return jdbc.sql("SELECT id FROM resale_order WHERE performance_id = ? AND status = ? ORDER BY id LIMIT ?")
                .params(performanceId, status.name(), limit).query(UUID.class).list();
    }

    void cancelListings(long performanceId) {
        jdbc.sql("UPDATE resale_listing SET status = 'CANCELLED', updated_at = now() WHERE performance_id = ? AND status = 'ACTIVE'").param(performanceId).update();
    }

    boolean hasOpenTrade(long performanceId) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM resale_order WHERE performance_id = ? AND status IN ('RESERVED', 'PAYING', 'PAID'))
                    OR EXISTS (SELECT 1 FROM resale_listing WHERE performance_id = ? AND status IN ('ACTIVE', 'RESERVED'))""")
                .params(performanceId, performanceId).query(Boolean.class).single();
    }

    /** PAID → REFUNDED. @return các đơn vừa đổi */
    List<UUID> refunded(Collection<UUID> ids) {
        return jdbc.sql("UPDATE resale_order SET status = 'REFUNDED', updated_at = now() WHERE id = ANY(?) AND status = 'PAID' RETURNING id")
                .param(new SqlArrayValue("uuid", ids.toArray())).query(UUID.class).list();
    }

    List<Payout> cancelPayouts(Collection<UUID> orderIds) {
        return jdbc.sql("""
                UPDATE resale_payout SET status = 'CANCELLED', updated_at = now()
                WHERE order_id = ANY(?) AND status IN ('PENDING', 'WITHHELD', 'APPROVED') RETURNING\s""" + PAYOUT)
                .param(new SqlArrayValue("uuid", orderIds.toArray())).query(ResaleRepository::payout).list();
    }

    // ---------- cho ban tổ chức ----------

    record Report(long performanceId, long active, long reserved, long sold, long soldAmount, List<Payout> withheldPayouts) {
    }

    Report report(long performanceId) {
        var withheld = payouts("status = 'WITHHELD' AND order_id IN (SELECT id FROM resale_order WHERE performance_id = ?) ORDER BY due_at, order_id LIMIT 1000",
                performanceId);
        return jdbc.sql("""
                SELECT count(*) FILTER (WHERE status = 'ACTIVE'), count(*) FILTER (WHERE status = 'RESERVED'), count(*) FILTER (WHERE status = 'SOLD'),
                       coalesce(sum(price) FILTER (WHERE status = 'SOLD'), 0)
                FROM resale_listing WHERE performance_id = ?""").param(performanceId)
                .query((rs, i) -> new Report(performanceId, rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), withheld)).single();
    }
}
