package com.ticketing.audit.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.inventory.InventoryApi;
import com.ticketing.inventory.StockAudit;

/** Invariant của kho do inventory tự kiểm tra; ở đây đối chiếu thêm vé đã bán ↔ đơn ↔ tiền ↔ vé QR ↔ voucher ↔ bán lại ↔ giá. Khi tách service, hai phía ở hai DB. */
@RestController
class InvariantController {

    private final JdbcClient jdbc;
    private final InventoryApi inventory;

    InvariantController(JdbcClient jdbc, InventoryApi inventory) {
        this.jdbc = jdbc;
        this.inventory = inventory;
    }

    record Report(long performanceId, boolean ok, List<StockAudit.Ga> ga, StockAudit.Seats seats, long overdueActiveHolds,
            long quotaViolations, long orderMismatches, long paymentMismatches, long ticketMismatches, long voucherMismatches, long resaleMismatches, long priceMismatches,
            List<StockAudit.Redis> redis) {
    }

    @GetMapping("/api/admin/invariants/{performanceId}")
    Report check(@PathVariable long performanceId) {
        StockAudit stock = inventory.audit(performanceId);
        // Vé đã bán (hold CONVERTED) khi và chỉ khi có đơn đã trả tiền. Hai lần đọc ở hai thời điểm: đang có đơn chạy thì có thể
        // lệch tạm thời, nên chỉ kết luận khi hệ thống đã yên.
        List<UUID> sold = inventory.soldHolds(performanceId);
        long orders = jdbc.sql("""
                WITH paid AS (SELECT hold_id FROM orders WHERE performance_id = ? AND status IN ('PAID', 'TICKET_ISSUED'))
                SELECT count(*) FROM paid FULL JOIN unnest(?) AS sold(hold_id) USING (hold_id)
                WHERE paid.hold_id IS NULL OR sold.hold_id IS NULL""")
                .params(performanceId, new SqlArrayValue("uuid", sold.toArray())).query(Long.class).single();
        // Tiền được giữ thì đơn phải là đã trả tiền; tiền đang chờ kho trả lời thì đơn cũng phải đang chờ. Khoản khác phải nằm ở
        // REFUND_PENDING/REFUNDED.
        long payments = jdbc.sql("""
                SELECT count(*) FROM payment p JOIN orders o ON o.id = p.order_id
                WHERE o.performance_id = ? AND (p.status = 'SUCCEEDED' AND o.status NOT IN ('PAID', 'TICKET_ISSUED')
                                                OR p.status = 'RECEIVED' AND o.status <> 'CONFIRMING')""")
                .param(performanceId).query(Long.class).single();
        // Đơn đã phát vé có đúng một mã QR còn hiệu lực cho mỗi vé đã mua (mã đã đổi chủ không tính); đơn khác không có mã nào.
        long tickets = jdbc.sql("""
                SELECT count(*) FROM orders o
                CROSS JOIN LATERAL (SELECT coalesce(sum(quantity), 0) AS n FROM order_item WHERE order_id = o.id) bought
                CROSS JOIN LATERAL (SELECT count(*) AS n FROM ticket WHERE order_id = o.id AND status <> 'REISSUED') issued
                WHERE o.performance_id = ? AND issued.n <> CASE WHEN o.status = 'TICKET_ISSUED' THEN bought.n ELSE 0 END""")
                .param(performanceId).query(Long.class).single();
        long vouchers = voucherMismatches(performanceId);
        long resale = resaleMismatches(performanceId);
        long prices = priceMismatches(performanceId);
        return new Report(performanceId, stock.ok() && orders == 0 && payments == 0 && tickets == 0 && vouchers == 0 && resale == 0 && prices == 0,
                stock.ga(), stock.seats(), stock.overdueActiveHolds(), stock.quotaViolations(), orders, payments, tickets,
                vouchers, resale, prices, stock.redis());
    }

    /** Đơn còn sống giữ đúng một lượt voucher với đúng số tiền giảm, đơn đã đóng thì đã trả lượt; và mỗi voucher đếm đúng số lượt. */
    private long voucherMismatches(long performanceId) {
        return jdbc.sql("""
                WITH closed(status) AS (VALUES ('EXPIRED'), ('CANCELLED'), ('REFUNDED')),
                mine AS (SELECT o.id, o.status IN (SELECT status FROM closed) AS closed, o.discount_amount, r.voucher_id, r.discount,
                                r.released_at IS NOT NULL AS released
                         FROM orders o LEFT JOIN voucher_redemption r ON r.order_id = o.id WHERE o.performance_id = ?)
                SELECT (SELECT count(*) FROM mine WHERE voucher_id IS NULL AND discount_amount <> 0
                                                     OR voucher_id IS NOT NULL AND (closed <> released OR discount <> discount_amount))
                     + (SELECT count(*) FROM voucher v WHERE v.id IN (SELECT voucher_id FROM mine)
                          AND v.total - v.remaining <> (SELECT count(*) FROM voucher_redemption r
                                                        WHERE r.voucher_id = v.id AND r.released_at IS NULL))""")
                .param(performanceId).query(Long.class).single();
    }

    /**
     * Mỗi vé trong đơn có giá bằng giá thấp nhất từng có hiệu lực trong 60 giây trước lúc giữ. Xếp các lần đổi giá và các vé lên cùng một dòng thời gian rồi quét
     * một lượt: khác cách mà catalog dùng khi bán, và không so từng vé với từng lần đổi giá.
     */
    private long priceMismatches(long performanceId) {
        return jdbc.sql("""
                WITH prices AS (SELECT id AS zone, '-infinity'::timestamptz AS at, price FROM price_zone WHERE performance_id = ?
                                UNION ALL SELECT c.price_zone_id, c.effective_at, c.price FROM price_change c JOIN price_zone z ON z.id = c.price_zone_id
                                WHERE z.performance_id = ?),
                sold AS (SELECT i.id AS item, i.price_zone_id AS zone, o.held_at, i.unit_price FROM orders o JOIN order_item i ON i.order_id = o.id
                         WHERE o.performance_id = ? AND o.held_at IS NOT NULL),
                before AS (SELECT item, max(price) OVER (PARTITION BY zone, change) AS price  -- giá đang có hiệu lực lúc bắt đầu 60 giây
                           FROM (SELECT item, zone, price, count(price) OVER (PARTITION BY zone ORDER BY at, item NULLS FIRST) AS change
                                 FROM (SELECT zone, at, price, NULL::bigint AS item FROM prices
                                       UNION ALL SELECT zone, held_at - interval '60 seconds', NULL, item FROM sold) e) n),
                during AS (SELECT item, min(price) OVER (PARTITION BY zone ORDER BY at RANGE BETWEEN interval '60 seconds' PRECEDING AND CURRENT ROW) AS price
                           FROM (SELECT zone, at, price, NULL::bigint AS item FROM prices UNION ALL SELECT zone, held_at, NULL, item FROM sold) e)
                SELECT count(*) FROM sold LEFT JOIN before USING (item) LEFT JOIN during USING (item)
                WHERE unit_price IS DISTINCT FROM least(before.price, during.price)""")
                .params(performanceId, performanceId, performanceId).query(Long.class).single();
    }

    /**
     * Mỗi tin đăng khớp với đúng một đơn đang mở hoặc đã trả tiền; mỗi đơn đã trả tiền có đúng một lần đổi chủ vé, một khoản thu và một khoản phải trả
     * người bán; mỗi vé đã đổi chủ có đúng một vé thay thế; và quota đếm đúng.
     */
    private long resaleMismatches(long performanceId) {
        return jdbc.sql("""
                WITH o AS (SELECT * FROM resale_order WHERE performance_id = ?),
                     l AS (SELECT * FROM resale_listing WHERE performance_id = ?),
                     t AS (SELECT * FROM ticket WHERE performance_id = ?)
                SELECT (SELECT count(*) FROM l LEFT JOIN o ON o.listing_id = l.id AND o.status IN ('RESERVED', 'PAYING', 'PAID')
                        WHERE l.status IS DISTINCT FROM CASE WHEN o.id IS NULL THEN CASE l.status WHEN 'CANCELLED' THEN 'CANCELLED' ELSE 'ACTIVE' END
                                                             WHEN o.status = 'PAID' THEN 'SOLD' ELSE 'RESERVED' END)
                     + (SELECT count(*) FROM o JOIN l ON l.id = o.listing_id LEFT JOIN t old ON old.id = l.ticket_id LEFT JOIN t new ON new.id = o.new_ticket_id
                        WHERE o.status = 'PAID' AND (old.status = 'REISSUED' AND old.user_id = l.seller_id AND new.replaces = old.id
                                                     AND new.user_id = o.buyer_id AND new.seat_id IS NOT DISTINCT FROM old.seat_id) IS NOT TRUE)
                     + (SELECT count(*) FROM t WHERE (status = 'REISSUED') <> EXISTS (SELECT 1 FROM ticket n WHERE n.replaces = t.id))
                     + (SELECT count(*) FROM o LEFT JOIN payment p ON p.order_id = o.id AND p.status = 'SUCCEEDED'
                        WHERE (o.status = 'PAID') <> (p.id IS NOT NULL) OR p.amount <> o.price)
                     + (SELECT count(*) FROM o LEFT JOIN resale_payout y ON y.order_id = o.id
                        WHERE (o.status = 'PAID') <> (y.order_id IS NOT NULL) OR y.amount > o.price)
                     + (SELECT count(*) FROM (SELECT user_id, quantity FROM resale_quota WHERE performance_id = ?) q
                        FULL JOIN (SELECT buyer_id, count(*) AS n FROM o WHERE status IN ('RESERVED', 'PAYING', 'PAID') GROUP BY buyer_id) b
                             ON b.buyer_id = q.user_id
                        WHERE coalesce(q.quantity, 0) <> coalesce(b.n, 0))""")
                .params(performanceId, performanceId, performanceId, performanceId).query(Long.class).single();
    }
}
