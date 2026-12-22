package com.ticketing.order.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.RedisKafkaContainers;
import com.ticketing.order.OrderApi.PaymentOutcome;
import com.ticketing.shared.BusinessException;

/** v3: cùng luồng, cộng các tình huống Postgres chậm hơn Redis. */
@Import(RedisKafkaContainers.class)
@TestPropertySource(properties = { "ticketing.inventory.ga-strategy=V3_REDIS_KAFKA",
        "ticketing.inventory.reconcile-interval=1h" })
class RedisOrderFlowTests extends OrderFlowTests {

    @Autowired
    KafkaListenerEndpointRegistry listeners;

    private void withLedgerPaused(Runnable body) {
        var container = listeners.getListenerContainer("inventory-ledger");
        container.pause();
        await("ledger paused", container::isContainerPaused);
        try {
            body.run();
        } finally {
            container.resume();
        }
    }

    /** Hold chưa vào Postgres thì vẫn có thể bị từ chối, nên chưa được nhận tiền; gọi lại sau thì được. */
    @Test
    void paymentWaitsUntilTheHoldIsInPostgres() {
        UUID[] id = new UUID[1];
        withLedgerPaused(() -> {
            id[0] = order(hold(1, 1), 1);
            orders.startPayment(id[0], 1);
            assertThatThrownBy(() -> orders.paymentSucceeded(id[0])).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.type()).isEqualTo("hold-not-settled"));
            assertThat(orderStatus(id[0])).isEqualTo("PAYMENT_PROCESSING");
        });
        awaitConsistent(99);
        assertThat(orders.paymentSucceeded(id[0])).isEqualTo(PaymentOutcome.PAID);
        awaitConsistent(99);
    }

    /** DB chưa biết vé đã bán và hold đã quá hạn từ lâu: sweeper không được trả vé về kho. */
    @Test
    void sweeperDoesNotReturnSoldTicketsWhenTheLedgerLags() {
        UUID holdId = hold(1, 1);
        UUID id = payingOrder(holdId, 1);
        withLedgerPaused(() -> {
            assertThat(orders.paymentSucceeded(id)).isEqualTo(PaymentOutcome.PAID);
            expiredSince(id, Duration.ofMinutes(5));
            await("sweeper applied the sale", () -> jdbc.sql("SELECT status FROM hold WHERE id = ?").param(holdId)
                    .query(String.class).single().equals("CONVERTED"));
            assertThat(inventory.gaAvailability(perf).getFirst().available()).isEqualTo(99);
        });
        awaitConsistent(99);
    }
}
