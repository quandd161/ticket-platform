package com.ticketing.payment.internal;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.ticketing.order.OrderApi;
import com.ticketing.order.OrderApi.PayableOrder;
import com.ticketing.order.OrderApi.PaymentOutcome;
import com.ticketing.payment.PaymentTarget;

/** Đơn mua lần đầu. Nằm ở đây vì {@code order} không được phụ thuộc {@code payment}. */
@Component
class OrderPayments implements PaymentTarget {

    private final OrderApi orders;

    OrderPayments(OrderApi orders) {
        this.orders = orders;
    }

    @Override
    public Kind kind() {
        return Kind.ORDER;
    }

    @Override
    public PayableOrder startPayment(UUID orderId, long userId) {
        return orders.startPayment(orderId, userId);
    }

    @Override
    public PaymentOutcome paymentSucceeded(UUID orderId) {
        return orders.paymentSucceeded(orderId);
    }

    @Override
    public void paymentFailed(UUID orderId) {
        orders.paymentFailed(orderId);
    }

    @Override
    public long buyerOf(UUID orderId) {
        return orders.buyerOf(orderId);
    }
}
