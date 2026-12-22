package com.ticketing.order.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.shared.BusinessException;

@RestController
class OrderController {

    private final OrderService orders;

    OrderController(OrderService orders) {
        this.orders = orders;
    }

    record CheckoutRequest(String voucherCode) {
    }

    record OrderResponse(UUID orderId, UUID holdId, String status, long totalAmount, String currency, Instant expiresAt,
            Instant serverTime, List<Order.Item> items) {
        static OrderResponse of(Order o) {
            return new OrderResponse(o.id(), o.holdId(), o.status().name(), o.totalAmount(), o.currency(), o.expiresAt(),
                    Instant.now(), o.items());
        }
    }

    @PostMapping("/api/holds/{holdId}/checkout")
    ResponseEntity<OrderResponse> checkout(@PathVariable UUID holdId, @RequestHeader("X-User-Id") long userId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody(required = false) CheckoutRequest req) {
        if (req != null && req.voucherCode() != null) {
            throw new BusinessException(HttpStatus.NOT_IMPLEMENTED, "not-implemented", "Vouchers arrive in P6");
        }
        var result = orders.checkout(holdId, userId, idempotencyKey);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(OrderResponse.of(result.order()));
    }

    @GetMapping("/api/orders/{orderId}")
    OrderResponse get(@PathVariable UUID orderId, @RequestHeader("X-User-Id") long userId) {
        return OrderResponse.of(orders.get(orderId, userId));
    }

    @PostMapping("/api/orders/{orderId}/cancel")
    OrderResponse cancel(@PathVariable UUID orderId, @RequestHeader("X-User-Id") long userId) {
        return OrderResponse.of(orders.cancel(orderId, userId));
    }
}
