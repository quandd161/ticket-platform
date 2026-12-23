package com.ticketing.payment;

import java.util.UUID;

/** API công khai của module payment. */
public interface PaymentApi {

    /**
     * Inventory đã trả lời cho một đơn đã nhận tiền: chốt đơn và tiền trong một transaction (giữ tiền, hoặc hoàn lại). Đi qua payment
     * chứ không thẳng tới order để luôn khoá payment trước, đơn sau, như khi xử lý webhook. Idempotent.
     */
    void saleDecided(UUID orderId, boolean sold);

    /**
     * Chuyển tiền cho user. Gọi cổng thanh toán, nên không gọi trong transaction. Idempotent theo {@code reference}.
     *
     * @throws com.ticketing.shared.BusinessException {@code 503 gateway-unavailable}: chưa biết đã chuyển hay chưa, gọi lại với cùng reference
     */
    void payOut(UUID reference, long userId, long amount, String currency);
}
