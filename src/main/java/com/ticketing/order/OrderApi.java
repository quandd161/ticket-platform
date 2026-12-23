package com.ticketing.order;

import java.time.Instant;
import java.util.UUID;

/**
 * API công khai của module order, dành cho module payment. Mọi lời gọi đều idempotent, và chạy được trong transaction của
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
}
