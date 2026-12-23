package com.ticketing.payment.internal;

import java.time.Instant;
import java.util.UUID;

import com.ticketing.payment.PaymentTarget;

/** {@code id} cũng là mã tham chiếu gửi sang cổng, nên gọi lại cổng không tạo giao dịch thứ hai. */
record Payment(UUID id, PaymentTarget.Kind kind, UUID orderId, String providerTxnId, long amount, String currency, Status status, String redirectUrl,
        Instant createdAt) {

    /** INITIATED → SUCCEEDED | FAILED | REFUND_PENDING → REFUNDED. RECEIVED: tiền đã về, chờ inventory bán vé rồi mới biết giữ hay
     * hoàn (ADR-0016). FAILED vẫn có thể thành công nếu tiền về muộn. */
    enum Status {
        INITIATED, RECEIVED, SUCCEEDED, FAILED, REFUND_PENDING, REFUNDED
    }
}
