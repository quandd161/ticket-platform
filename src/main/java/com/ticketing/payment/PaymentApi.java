package com.ticketing.payment;

import java.util.Map;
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

    // ---------- hoàn tiền của đơn đã nhận (ADR-0026). Chỉ ghi lại việc phải làm; job gửi sang cổng sau. Gọi trong transaction, trước khi khoá đơn. ----------

    /**
     * Hoàn một phần tiền của đơn.
     *
     * @param reference mỗi reference chỉ hoàn một lần; dùng lại thì {@link org.springframework.dao.DuplicateKeyException}
     * @throws com.ticketing.shared.BusinessException {@code 409 not-refundable} nếu đơn không còn giữ đủ chừng đó tiền
     */
    void refundPart(UUID reference, UUID orderId, long userId, long amount, String reason);

    /**
     * Hoàn phần chưa hoàn của mọi đơn này, và khoá tiền của chúng tới hết transaction. Gọi lại thì không còn gì để hoàn.
     *
     * @param payers id đơn → người đã trả tiền
     */
    void refundRest(Map<UUID, Long> payers, String reason);

    /** Cổng đã nhận lệnh hoàn của {@code reference} chưa. */
    boolean refundSent(UUID reference);
}
