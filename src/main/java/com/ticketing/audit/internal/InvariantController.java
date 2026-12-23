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

/** Invariant của kho do inventory tự kiểm tra; ở đây đối chiếu thêm vé đã bán ↔ đơn ↔ tiền ↔ vé QR ↔ voucher. Khi tách service, hai phía ở hai DB. */
@RestController
class InvariantController {

    private final JdbcClient jdbc;
    private final InventoryApi inventory;

    InvariantController(JdbcClient jdbc, InventoryApi inventory) {
        this.jdbc = jdbc;
        this.inventory = inventory;
    }

    record Report(long performanceId, boolean ok, List<StockAudit.Ga> ga, StockAudit.Seats seats, long overdueActiveHolds,
            long quotaViolations, long orderMismatches, long paymentMismatches, long ticketMismatches, long voucherMismatches,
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
        // Đơn đã phát vé có đúng một mã QR cho mỗi vé đã mua; đơn khác không có mã nào.
        long tickets = jdbc.sql("""
                SELECT count(*) FROM orders o
                CROSS JOIN LATERAL (SELECT coalesce(sum(quantity), 0) AS n FROM order_item WHERE order_id = o.id) bought
                CROSS JOIN LATERAL (SELECT count(*) AS n FROM ticket WHERE order_id = o.id) issued
                WHERE o.performance_id = ? AND issued.n <> CASE WHEN o.status = 'TICKET_ISSUED' THEN bought.n ELSE 0 END""")
                .param(performanceId).query(Long.class).single();
        long vouchers = voucherMismatches(performanceId);
        return new Report(performanceId, stock.ok() && orders == 0 && payments == 0 && tickets == 0 && vouchers == 0,
                stock.ga(), stock.seats(), stock.overdueActiveHolds(), stock.quotaViolations(), orders, payments, tickets,
                vouchers, stock.redis());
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
}
