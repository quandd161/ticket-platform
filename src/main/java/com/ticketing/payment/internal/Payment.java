package com.ticketing.payment.internal;

import java.time.Instant;
import java.util.UUID;

/** {@code id} cũng là mã tham chiếu gửi sang cổng, nên gọi lại cổng không tạo giao dịch thứ hai. */
record Payment(UUID id, UUID orderId, String providerTxnId, long amount, String currency, Status status, String redirectUrl,
        Instant createdAt) {

    /** INITIATED → SUCCEEDED | FAILED | REFUND_PENDING → REFUNDED. FAILED vẫn có thể thành công nếu tiền về muộn. */
    enum Status {
        INITIATED, SUCCEEDED, FAILED, REFUND_PENDING, REFUNDED
    }
}
