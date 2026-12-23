package com.ticketing.payment.internal;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.payment.PaymentTarget.Kind;
import com.ticketing.shared.BusinessException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
class PaymentController {

    private final PaymentService payments;
    private final PaymentProperties props;
    private final JsonMapper json;

    PaymentController(PaymentService payments, PaymentProperties props, JsonMapper json) {
        this.payments = payments;
        this.props = props;
        this.json = json;
    }

    record PaymentResponse(UUID paymentId, UUID orderId, String status, long amount, String currency, String redirectUrl) {
        static PaymentResponse of(Payment p) {
            return new PaymentResponse(p.id(), p.orderId(), p.status().name(), p.amount(), p.currency(), p.redirectUrl());
        }
    }

    /** Không cần Idempotency-Key: mỗi đơn chỉ có một giao dịch đang mở, gọi lại trả về chính nó. */
    @PostMapping("/api/orders/{orderId}/payments")
    PaymentResponse start(@PathVariable UUID orderId, @RequestHeader("X-User-Id") long userId) {
        return PaymentResponse.of(payments.start(Kind.ORDER, orderId, userId));
    }

    @PostMapping("/api/resale/orders/{orderId}/payments")
    PaymentResponse startResale(@PathVariable UUID orderId, @RequestHeader("X-User-Id") long userId) {
        return PaymentResponse.of(payments.start(Kind.RESALE, orderId, userId));
    }

    @PostMapping("/api/payments/webhooks/mock")
    void webhook(@RequestBody byte[] body, @RequestHeader(name = WebhookSignature.HEADER, required = false) String signature) {
        if (!WebhookSignature.matches(props.webhookSecret(), body, signature)) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "invalid-signature", "Webhook signature does not match");
        }
        PaymentService.Webhook event;
        try {
            event = json.readValue(body, PaymentService.Webhook.class);
        } catch (JacksonException e) {
            throw BusinessException.invalid("malformed webhook");
        }
        if (event.eventId() == null || event.merchantRef() == null || event.status() == null) {
            throw BusinessException.invalid("eventId, merchantRef and status are required");
        }
        payments.onWebhook(event, new String(body, StandardCharsets.UTF_8));
    }
}
