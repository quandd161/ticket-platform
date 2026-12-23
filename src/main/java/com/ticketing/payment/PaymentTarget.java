package com.ticketing.payment;

import java.util.UUID;

import com.ticketing.order.OrderApi.PayableOrder;
import com.ticketing.order.OrderApi.PaymentOutcome;

/**
 * Thứ được trả tiền: đơn mua lần đầu, hoặc đơn mua lại vé. Module sở hữu đơn cài đặt interface này, còn payment lo giao dịch, webhook, đối soát và
 * hoàn tiền giống nhau cho mọi loại. Yêu cầu như {@link com.ticketing.order.OrderApi}: idempotent, chạy được trong transaction của bên gọi.
 */
public interface PaymentTarget {

    enum Kind {
        ORDER, RESALE
    }

    Kind kind();

    PayableOrder startPayment(UUID orderId, long userId);

    PaymentOutcome paymentSucceeded(UUID orderId);

    void paymentFailed(UUID orderId);

    long buyerOf(UUID orderId);
}
