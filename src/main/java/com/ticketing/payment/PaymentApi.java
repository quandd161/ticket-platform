package com.ticketing.payment;

import java.util.UUID;

/** API công khai của module payment. */
public interface PaymentApi {

    /**
     * Inventory đã trả lời cho một đơn đã nhận tiền: chốt đơn và tiền trong một transaction (giữ tiền, hoặc hoàn lại). Đi qua payment
     * chứ không thẳng tới order để luôn khoá payment trước, đơn sau, như khi xử lý webhook. Idempotent.
     */
    void saleDecided(UUID orderId, boolean sold);
}
