package com.ticketing.order;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.ticketing.catalog.Price;

/**
 * API công khai của module order, dành cho module payment và ticketing. Mọi lời gọi đều idempotent, và chạy được trong transaction của
 * bên gọi (không tự đánh dấu rollback).
 */
public interface OrderApi {

    enum PaymentOutcome {
        /** Đơn đã được thanh toán: do lời gọi này hoặc một lời gọi trước. */
        PAID,
        /** Đơn đã nhận tiền, đang chờ inventory bán vé. Kết quả đến sau, qua {@link #saleDecided}. */
        CONFIRMING,
        /** Tiền đã về nhưng vé không còn được giữ (đơn hết hạn hoặc đã huỷ). Bên gọi phải hoàn tiền. */
        TOO_LATE
    }

    /** @param expiresAt sau mốc này không được nhận tiền mới */
    record PayableOrder(UUID orderId, long amount, String currency, Instant expiresAt) {
    }

    /**
     * RESERVED | PAYMENT_FAILED → PAYMENT_PROCESSING. Từ lúc này vé được giữ thêm một khoảng ân hạn sau hạn của đơn.
     *
     * @throws com.ticketing.shared.BusinessException {@code 410 order-expired}, {@code 409 order-not-payable}
     */
    PayableOrder startPayment(UUID orderId, long userId);

    /**
     * Tiền đã về. Ném lỗi {@code 503} khi chưa kết luận được (v3: hold chưa ghi xong vào Postgres); gọi lại sau.
     */
    PaymentOutcome paymentSucceeded(UUID orderId);

    /**
     * Inventory đã trả lời: CONFIRMING → PAID, hoặc EXPIRED nếu vé không còn. Đơn đã có kết quả thì giữ nguyên.
     *
     * @return PAID hoặc TOO_LATE, theo trạng thái cuối cùng của đơn
     */
    PaymentOutcome saleDecided(UUID orderId, boolean sold);

    /** PAYMENT_PROCESSING → PAYMENT_FAILED. User được trả lại cho tới khi đơn hết hạn. Trạng thái khác: không làm gì. */
    void paymentFailed(UUID orderId);

    /** Người mua, để báo tin về đơn. */
    long buyerOf(UUID orderId);

    /** Số tiền thật đã trả cho một vé của dòng đơn này: giá vé trừ phần giảm giá của cả đơn, chia theo giá. */
    Price paidPerTicket(long orderItemId);

    /** Số vé trong các đơn còn sống, trừ vé đã trả lại, kể cả chưa trả tiền, theo khu giá. Khu chưa có đơn nào thì không có trong kết quả. */
    Map<Long, Long> demand(long performanceId);

    // ---------- huỷ suất diễn, trả vé (ADR-0026) ----------

    /** @param amount tiền ta còn giữ của đơn này, chưa trừ đi khoản nào sắp hoàn */
    record SoldOrder(UUID orderId, long userId, long amount, String currency) {
    }

    /** Đơn đã trả tiền và chưa hoàn. Quét cả bảng đơn, nên chỉ dùng cho việc hiếm. */
    List<SoldOrder> sold(long performanceId, int limit);

    /** Đơn chưa trả tiền → CANCELLED, trừ đơn đang có tiền trên đường. @return số đơn vừa huỷ */
    int cancelUnpaid(long performanceId);

    /** Còn đơn nào chưa ngã ngũ (chưa trả tiền, hoặc đang chờ tiền) không. */
    boolean hasOpenOrders(long performanceId);

    /** PAID | TICKET_ISSUED → REFUNDED và trả lượt voucher. Khoá tiền của đơn trước ({@code PaymentApi.refundRest}). */
    void refunded(Collection<UUID> orderIds);

    /** Kho cần gì để nhận lại một vé. {@code seatId} null = vé đứng. */
    record ReturnedPlace(UUID holdId, Long seatId, Long gaInventoryId) {
    }

    /**
     * Một vé của dòng đơn này đã được trả lại; đơn vẫn là TICKET_ISSUED. Khoá đơn tới hết transaction.
     *
     * @param refunded phần tiền của đơn này phải hoàn; 0 nếu tiền hoàn lấy từ đơn khác (vé mua lại)
     * @return rỗng nếu đơn không còn ở trạng thái đã phát vé
     */
    Optional<ReturnedPlace> ticketReturned(UUID orderId, long orderItemId, long refunded);

    // ---------- phát vé: chính bảng đơn là hàng đợi, đơn PAID là đơn chưa có vé ----------

    record PaidOrder(UUID orderId, long userId, long performanceId, List<Item> items) {

        /** {@code seatId} null = vé đứng */
        public record Item(long orderItemId, Long seatId, long priceZoneId, int quantity) {
        }
    }

    /** Đơn PAID, cũ nhất trước, trừ các đơn trong {@code except}. */
    List<UUID> awaitingTickets(int limit, Collection<UUID> except);

    /** Khoá các đơn này tới hết transaction của bên gọi. Đơn không còn PAID hoặc đang bị khoá thì không có trong kết quả. */
    List<PaidOrder> lockPaid(Collection<UUID> orderIds);

    /** PAID → TICKET_ISSUED. Gọi trong cùng transaction với việc ghi vé. */
    void ticketsIssued(Collection<UUID> orderIds);
}
