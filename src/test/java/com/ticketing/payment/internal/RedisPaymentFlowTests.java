package com.ticketing.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.RedisKafkaContainers;

/** v3: cùng luồng, cộng trường hợp tiền về trước khi hold vào Postgres. */
@Import(RedisKafkaContainers.class)
@TestPropertySource(properties = { "ticketing.inventory.ga-strategy=V3_REDIS_KAFKA",
        "ticketing.inventory.reconcile-interval=1h" })
class RedisPaymentFlowTests extends PaymentFlowTests {

    @Autowired
    KafkaListenerEndpointRegistry listeners;

    /** Webhook nhận 503, không bị đánh dấu là đã xử lý, và lần gửi lại thành công. */
    @Test
    void webhookIsRetriedUntilTheHoldIsInPostgres() {
        var ledger = listeners.getListenerContainer("inventory-ledger");
        ledger.pause();
        UUID orderId;
        try {
            await("ledger paused", ledger::isContainerPaused);
            orderId = order(hold(USER, 1), USER);
            Map payment = startOk(orderId);
            pay(payment, "SUCCESS");
            sleep(1_200);
            assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_PROCESSING");
            assertThat(paymentStatus(payment.get("paymentId"))).isEqualTo("INITIATED");
        } finally {
            ledger.resume();
        }
        await("order paid", () -> orderStatus(orderId).equals("PAID"));
        awaitConsistent(CAPACITY - 1);
    }
}
