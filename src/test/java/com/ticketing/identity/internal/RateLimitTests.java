package com.ticketing.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;

import com.ticketing.RedisContainer;
import com.ticketing.SaleFlowTest;

@Import(RedisContainer.class)
@TestPropertySource(properties = { "ticketing.rate-limit.enabled=true",
        "ticketing.rate-limit.rules[0].endpoint=POST /api/performances/{performanceId}/holds", "ticketing.rate-limit.rules[0].by=USER",
        "ticketing.rate-limit.rules[0].burst=5", "ticketing.rate-limit.rules[0].per-second=2",
        "ticketing.rate-limit.rules[1].endpoint=GET /api/performances/{performanceId}", "ticketing.rate-limit.rules[1].by=IP",
        "ticketing.rate-limit.rules[1].burst=3", "ticketing.rate-limit.rules[1].per-second=0.01" })
@SuppressWarnings("rawtypes")
class RateLimitTests extends SaleFlowTest {

    @Autowired
    GenericContainer<?> redis;

    private ResponseEntity<Map> tryHold(long user) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/holds", user, UUID.randomUUID().toString(),
                Map.of("gaInventoryId", ga, "quantity", 5)); // quá giới hạn vé → 422, không tốn vé
    }

    @Test
    void limitsEachUserSeparatelyAndRecovers() throws Exception {
        AtomicInteger passed = new AtomicInteger();
        long start = System.nanoTime();
        concurrently(i -> tryHold(501).getStatusCode().value() == 422 ? passed.incrementAndGet() : null, 40);
        double seconds = (System.nanoTime() - start) / 1e9;
        assertThat(passed.get()).isBetween(5, 5 + (int) Math.ceil(2 * seconds));
        var limited = tryHold(501);
        assertProblem(limited, 429, "rate-limited");
        assertThat(limited.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(tryHold(502).getStatusCode().value()).isEqualTo(422);
        await("bucket refills", () -> tryHold(501).getStatusCode().value() == 422);
    }

    @Test
    void limitsAnIpAcrossUsers() {
        int[] statuses = new int[5];
        for (int i = 0; i < statuses.length; i++) {
            statuses[i] = call(HttpMethod.GET, "/api/performances/" + perf, 600 + i, "-", null).getStatusCode().value();
        }
        assertThat(statuses).containsExactly(200, 200, 200, 429, 429);
    }

    /** Redis treo: bán hàng không dừng, và chỉ request đầu phải chờ timeout. */
    @Test
    void redisOutageDoesNotStopSales() {
        var docker = redis.getDockerClient();
        docker.pauseContainerCmd(redis.getContainerId()).exec();
        try {
            long start = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                assertThat(tryHold(700).getStatusCode().value()).isEqualTo(422);
            }
            assertThat((System.nanoTime() - start) / 1e9).isLessThan(6);
        } finally {
            docker.unpauseContainerCmd(redis.getContainerId()).exec();
        }
        await("limits again", () -> tryHold(700).getStatusCode().value() == 429);
    }
}
