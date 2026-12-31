package com.ticketing.inventory.internal;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.RedisKafkaContainers;

/** v3: ghế vẫn ở Postgres, nhưng giới hạn mỗi user dùng chung với vé đứng ở Redis. */
@Import(RedisKafkaContainers.class)
@TestPropertySource(properties = { "ticketing.inventory.ga-strategy=V3_REDIS_KAFKA",
        "ticketing.inventory.reconcile-interval=1h" })
class RedisSeatFlowTests extends SeatFlowTests {

    @Autowired
    StringRedisTemplate redis;
    @Autowired
    KafkaListenerEndpointRegistry listeners;

    /** Vé đứng đã trả ở Redis nhưng DB chưa ghi: user được bảo thử lại, không bị báo nhầm là vượt giới hạn. */
    @Test
    void quotaStillBeingWrittenIsRetryable() {
        long seat = jdbc.sql("SELECT min(seat_id) FROM seat_inventory WHERE performance_id = ?").param(perf)
                .query(Long.class).single();
        var body = Map.of("seatIds", List.of(seat));
        UUID standing = hold(USER, 4);
        awaitHoldInDatabase(standing);
        var ledger = listeners.getListenerContainer("inventory-ledger");
        ledger.pause();
        try {
            await("ledger paused", ledger::isContainerPaused);
            call(HttpMethod.DELETE, "/api/holds/" + standing, USER, "unused", null);
            assertProblem(call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER, "lag-" + perf, body), 503,
                    "quota-not-settled");
        } finally {
            ledger.resume();
        }
        awaitConsistentLedger();
        await("same key works after the ledger caught up", () -> call(HttpMethod.POST, "/api/performances/" + perf + "/holds",
                USER, "lag-" + perf, body).getStatusCode().value() == 201);
        hold(USER, 3); // lần 503 không để lại quota thừa ở Redis
        assertProblem(call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER, "over-" + perf,
                Map.of("gaInventoryId", ga, "quantity", 1)), 422, "limit-exceeded");
        awaitConsistent(CAPACITY - 3);
    }

    /** Đợt được kéo dài, bộ đếm ở Redis đã hết hạn theo giờ đóng cũ: phải nói là vượt giới hạn, đừng bảo người ta thử lại mãi. */
    @Test
    void theLimitSurvivesAnExtendedPhase() {
        long seat = jdbc.sql("SELECT min(seat_id) FROM seat_inventory WHERE performance_id = ?").param(perf).query(Long.class).single();
        awaitHoldInDatabase(hold(USER, 4));
        long phase = jdbc.sql("UPDATE sale_phase SET starts_at = now() - interval '3 hours', earliest_end = now() - interval '2 hours' WHERE performance_id = ? RETURNING id")
                .param(perf).query(Long.class).single();
        redis.delete(RedisStock.quotaKey(phase, USER));
        await("told about the limit", () -> { // instance nhớ lịch bán 5 giây
            var answer = call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER, UUID.randomUUID().toString(), Map.of("seatIds", List.of(seat)));
            return "limit-exceeded".equals(answer.getBody().get("title"));
        });
        awaitConsistent(CAPACITY - 4);
    }
}
