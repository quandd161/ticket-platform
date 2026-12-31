package com.ticketing.order.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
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
    @Autowired
    StringRedisTemplate redis;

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

    /** Đơn 0 đồng chốt ngay lúc mở thanh toán, không có webhook gửi lại hộ: người mua gửi lại, và chỉ có một giao dịch. */
    @Test
    void aFreeOrderIsConfirmedOnceTheHoldIsInPostgres() {
        String code = "FREE-" + perf;
        admin("/api/admin/vouchers", Map.of("code", code, "percentOff", 100, "total", 1, "startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(600).toString()));
        String[] path = new String[1];
        withLedgerPaused(() -> {
            var order = call(HttpMethod.POST, "/api/holds/" + hold(1, 1) + "/checkout", 1, UUID.randomUUID().toString(), Map.of("voucherCode", code));
            path[0] = "/api/orders/" + order.getBody().get("orderId") + "/payments";
            assertProblem(call(HttpMethod.POST, path[0], 1, "-", null), 503, "hold-not-settled");
        });
        await("paid", () -> call(HttpMethod.POST, path[0], 1, "-", null).getStatusCode().value() != 503);
        UUID id = UUID.fromString(path[0].split("/")[3]);
        await("order paid", () -> Set.of("PAID", "TICKET_ISSUED").contains(orderStatus(id)));
        assertThat(jdbc.sql("SELECT status FROM payment WHERE order_id = ?").param(id).query(String.class).list()).containsExactly("SUCCEEDED");
        awaitConsistent(99);
    }

    /** Redis failover ngay sau khi bán, thay đổi cuối chưa kịp sang replica: mất cả trạng thái lẫn event. Tái hiện được ở scripts/chaos.sh. */
    @Test
    void aSaleForgottenByRedisIsNotUndone() {
        UUID holdId = hold(1, 1);
        UUID id = payingOrder(holdId, 1);
        redis.opsForValue().set("ga:relay-lock", "nobody"); // relay đứng, event nằm lại ở Redis
        try {
            await("relay stopped", () -> { sleep(1_100); return true; });
            assertThat(orders.paymentSucceeded(id)).isEqualTo(PaymentOutcome.PAID);
            redis.delete("ga:events");
            redis.opsForHash().put("hold:" + holdId, "status", "ACTIVE");
            redis.opsForHash().put("ga:" + ga, "unsettled", "0");
        } finally {
            redis.delete("ga:relay-lock");
        }
        expiredSince(id, Duration.ofMinutes(5));
        sleep(1_000); // sweeper chạy mỗi 200 ms
        assertThat(jdbc.sql("SELECT status FROM hold WHERE id = ?").param(holdId).query(String.class).single()).isEqualTo("CONVERTED");
        awaitConsistent(99);
    }

    /** Redis đã bán nhưng transaction ghi Postgres rollback (app chết đúng lúc đó): event sẽ tới sau, nên vé vẫn là đã bán. */
    @Test
    void aSaleKnownOnlyToRedisCounts() {
        UUID holdId = hold(1, 1);
        assertThat(settlement.isSold(holdId)).isFalse();
        redis.opsForHash().put("hold:" + holdId, "status", "CONVERTED");
        assertThat(settlement.isSold(holdId)).isTrue();
    }

    /** Chiều ngược lại: Redis quên là vé đã được trả về kho. */
    @Test
    void ticketsAlreadyReturnedAreNotSold() {
        UUID holdId = hold(1, 1);
        UUID id = payingOrder(holdId, 1);
        settlement.releaseHold(holdId);
        awaitConsistent(100);
        redis.opsForHash().put("hold:" + holdId, "status", "ACTIVE");
        assertThat(orders.paymentSucceeded(id)).isEqualTo(PaymentOutcome.TOO_LATE);
        assertThat(settlement.isSold(holdId)).isFalse();
        awaitConsistent(100);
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
