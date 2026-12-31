package com.ticketing.waitingroom.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.RedisContainer;
import com.ticketing.SaleFlowTest;

/** Job cho vào tắt (tick 1h); test tự gọi để kiểm soát thời điểm. */
import com.ticketing.waitingroom.Room;

@Import(RedisContainer.class)
@TestPropertySource(properties = "ticketing.waiting-room.tick=1h")
@SuppressWarnings("rawtypes")
class WaitingRoomTests extends SaleFlowTest {

    @Autowired
    RedisQueue queue;
    @Autowired
    WaitingRoomService rooms;
    @Autowired
    StringRedisTemplate redis;

    @AfterEach
    void removeRoom() {
        rooms.close(perf);
    }

    private Room open(long opensInSeconds, int perSecond, int maxActive, int passTtlSeconds) {
        var res = call(HttpMethod.PUT, "/api/admin/performances/" + perf + "/waiting-room", 0, "-",
                Map.of("opensAt", Instant.now().plusSeconds(opensInSeconds).toString(), "admitPerSecond", perSecond,
                        "maxActive", maxActive, "passTtlSeconds", passTtlSeconds));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(204);
        return new Room(perf, Instant.now().plusSeconds(opensInSeconds), perSecond, maxActive, Duration.ofSeconds(passTtlSeconds));
    }

    private ResponseEntity<Map> join(long user) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/queue", user, "-", null);
    }

    private Map look(long user) {
        return call(HttpMethod.GET, "/api/performances/" + perf + "/queue", user, "-", null).getBody();
    }

    private ResponseEntity<Map> holdWith(String pass, long user) {
        var req = http.post().uri("/api/performances/{p}/holds", perf).header("X-User-Id", String.valueOf(user))
                .header("Idempotency-Key", UUID.randomUUID().toString());
        return (pass == null ? req : req.header(QueuePass.HEADER, pass)).body(Map.of("gaInventoryId", ga, "quantity", 1))
                .retrieve().toEntity(Map.class);
    }

    private List<Long> admittedAmong(LongStream users) {
        return users.filter(u -> "ADMITTED".equals(look(u).get("state"))).boxed().toList();
    }

    @Test
    void holdsNeedAPassOfTheSameUserAndPerformance() {
        hold(1, 1); // chưa có phòng chờ: mua thẳng
        open(-1, 100, 100, 60);
        assertProblem(holdWith(null, 2), 403, "queue-required");
        assertThat(join(2).getBody()).containsEntry("state", "WAITING").containsEntry("ticket", 1);
        assertProblem(holdWith("9999999999999.AAAA", 2), 403, "queue-required");
        rooms.admit();
        String pass = (String) look(2).get("pass");
        assertThat(holdWith(pass, 2).getStatusCode().value()).isEqualTo(201);
        assertProblem(holdWith(pass, 3), 403, "queue-required");
        String extended = (Long.parseLong(pass.substring(0, 13)) + 1) + pass.substring(13);
        assertProblem(holdWith(extended, 2), 403, "queue-required");
        assertProblem(call(HttpMethod.GET, "/api/performances/" + perf + "/queue", 77, "-", null), 404, "not-found");
    }

    /** Redis đầy (ADR-0027): người mới phải thử lại sau, người đã xếp hàng vẫn được cho vào. */
    @Test
    void fullRedisTurnsAwayNewcomersButKeepsServingTheQueue() {
        open(-1, 100, 100, 60);
        assertThat(join(1).getBody()).containsEntry("state", "WAITING");
        maxMemory("1");
        try {
            assertProblem(join(2), 503, "overloaded");
            assertThat(join(1).getBody()).containsEntry("state", "WAITING").containsEntry("ticket", 1);
            rooms.admit();
            assertThat(look(1)).containsEntry("state", "ADMITTED");
        } finally {
            maxMemory("0");
        }
        assertThat(join(2).getBody()).containsEntry("state", "WAITING").containsEntry("ticket", 2);
    }

    private void maxMemory(String bytes) {
        redis.execute((RedisCallback<Void>) c -> {
            c.serverCommands().setConfig("maxmemory", bytes);
            return null;
        });
    }

    @Test
    void earlyArrivalsAreShuffledLaterOnesAreFirstComeFirstServed() {
        open(3_600, 20, 1_000, 60);
        for (long u = 1; u <= 40; u++) {
            assertThat(join(u).getBody()).containsEntry("state", "WAITING_FOR_OPEN").containsEntry("ticket", null);
        }
        rooms.admit();
        assertThat(rooms.progress(perf).admitted()).isZero(); // chưa tới giờ

        Room opened = open(-1, 20, 1_000, 60);
        for (long u = 101; u <= 120; u++) {
            assertThat(join(u).getBody()).containsEntry("ticket", (int) (40 + u - 100));
        }
        join(101); // vào lại không mất chỗ, không được chỗ thứ hai
        List<Object> tickets = new ArrayList<>();
        LongStream.rangeClosed(1, 40).forEach(u -> tickets.add(look(u).get("ticket")));
        assertThat(tickets).containsExactlyInAnyOrderElementsOf(LongStream.rangeClosed(1, 40).mapToObj(i -> (Object) (int) i).toList());
        assertThat(tickets).isNotEqualTo(LongStream.rangeClosed(1, 40).mapToObj(i -> (int) i).toList()); // xác suất trùng 1/40!

        queue.admit(opened);
        rooms.admit();
        List<Long> first = admittedAmong(LongStream.rangeClosed(1, 40));
        assertThat(first).hasSizeGreaterThanOrEqualTo(20);
        assertThat(admittedAmong(LongStream.rangeClosed(101, 120))).isEmpty();
        // số thứ tự không đổi khi hàng tiến lên: người có số <= admitted là người đã vào
        long admitted = rooms.progress(perf).admitted();
        assertThat(first).hasSize((int) admitted).allSatisfy(u -> assertThat((int) tickets.get((int) (u - 1))).isLessThanOrEqualTo((int) admitted));
        assertThat(look(120)).containsEntry("ticket", 60);
    }

    /** Quanh giờ mở: hỏi theo thứ tự trong hàng, đủ thưa để service chịu được, và ai cũng biết số trước khi tới lượt. */
    @Test
    void crowdIsToldToAskInQueueOrder() {
        int perSecond = 5_000; // ticketing.waiting-room.asks-per-second
        long users = 200_000;
        seed(users);
        open(10, 500, 1_000, 60);
        long first = pollAfterMs(1), middle = pollAfterMs(users / 2), last = pollAfterMs(users);
        assertThat(first).isBetween(5_000L, 10_000L);
        assertThat(middle - first).isCloseTo(1000 * users / 2 / perSecond, within(3_000L));
        assertThat(last - first).isCloseTo(1000 * users / perSecond, within(3_000L));

        open(3_600, 500, 1_000, 60);
        assertThat(pollAfterMs(1)).as("long queue, asks less often").isEqualTo(1000 * users / perSecond);
        seed(100);
        assertThat(pollAfterMs(1)).as("short queue").isEqualTo(30_000);

        seed(users);
        open(10, 20_000, 1_000, 60);
        assertThat(pollAfterMs(users)).as("never slower than the admission rate").isLessThanOrEqualTo(10_000 + 1000 * users / 20_000);
    }

    private long pollAfterMs(long user) {
        return ((Number) look(user).get("pollAfterMs")).longValue();
    }

    /** User i đứng thứ i trong hàng. */
    private void seed(long users) {
        String key = "wr:{" + perf + "}:queue";
        redis.delete(key);
        redis.execute(new DefaultRedisScript<>(
                "for i = 1, ARGV[1] do redis.call('ZADD', KEYS[1], i / (ARGV[1] + 1), i) end return 1", Long.class),
                List.of(key), Long.toString(users));
    }

    /** Nhiều instance cùng gọi: tổng tốc độ vẫn là admitPerSecond, và không quá maxActive người cùng lúc. */
    @Test
    void admissionRateAndCapacityHoldAcrossInstances() throws Exception {
        Room room = open(-1, 50, 80, 2);
        concurrently(i -> queue.join(room, i + 1L), 300);
        long start = System.nanoTime();
        concurrently(i -> {
            for (int k = 0; k < 20; k++) {
                queue.admit(room);
                Thread.sleep(20);
            }
            return null;
        }, 8);
        double seconds = (System.nanoTime() - start) / 1e9;
        long admitted = queue.admit(room);
        assertThat(admitted).isGreaterThanOrEqualTo(50).isLessThanOrEqualTo((long) (50 + 50 * seconds) + 1);
        await("full", () -> queue.admit(room) == 80);
        Thread.sleep(300);
        assertThat(queue.admit(room)).as("capacity").isEqualTo(80);
        await("expired passes make room", () -> queue.admit(room) > 80);
        await("everybody gets in", () -> queue.admit(room) == 300);
    }

    @Test
    void expiredPassDoesNotWork() throws Exception {
        open(-1, 10, 10, 1);
        join(5);
        rooms.admit();
        String pass = (String) look(5).get("pass");
        Thread.sleep(1_100);
        assertProblem(holdWith(pass, 5), 403, "queue-required");
        assertThat(join(5).getBody()).containsEntry("state", "WAITING").containsEntry("ticket", 2); // xếp hàng lại từ cuối
    }

    @Test
    void validatesRooms() {
        String path = "/api/admin/performances/%d/waiting-room";
        var body = Map.of("opensAt", Instant.now().toString(), "admitPerSecond", 0, "maxActive", 1, "passTtlSeconds", 1);
        assertProblem(call(HttpMethod.PUT, path.formatted(perf), 0, "-", body), 400, "invalid-request");
        var ok = Map.of("opensAt", Instant.now().toString(), "admitPerSecond", 1, "maxActive", 1, "passTtlSeconds", 1);
        assertProblem(call(HttpMethod.PUT, path.formatted(999_999_999), 0, "-", ok), 404, "not-found");
        assertProblem(join(1), 404, "not-found");
        assertProblem(call(HttpMethod.GET, path.formatted(perf), 0, "-", null), 404, "not-found");
        open(60, 7, 9, 30);
        assertThat(call(HttpMethod.GET, path.formatted(perf), 0, "-", null).getBody()).containsEntry("admitPerSecond", 7).containsEntry("maxActive", 9)
                .containsEntry("passTtlSeconds", 30);
    }
}
