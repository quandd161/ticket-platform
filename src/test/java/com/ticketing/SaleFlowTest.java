package com.ticketing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import com.ticketing.inventory.HoldSettlement;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.order.OrderApi;

/** Khung chung cho test đi từ hold tới đơn và thanh toán, qua HTTP. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = { "ticketing.inventory.hold-ttl=1h", "ticketing.inventory.sweeper.interval=200ms",
        "ticketing.order.sweeper-interval=200ms",
        "ticketing.inventory.seats.availability-cache=0s", "ticketing.inventory.seats.stream-interval=200ms", "ticketing.order.payment-grace=2m" })
@SuppressWarnings({ "unchecked", "rawtypes" })
public abstract class SaleFlowTest {

    protected static final int CAPACITY = 100;
    protected static final long PRICE = 1_500_000;
    protected static final int ROWS = 3;
    protected static final int SEATS_PER_ROW = 10;
    protected static final long VIP_PRICE = 4_000_000;
    protected static final long USER = 1;

    @LocalServerPort
    protected int port;
    @Autowired
    protected OrderApi orders;
    @Autowired
    protected InventoryApi inventory;
    @Autowired
    protected HoldSettlement settlement;
    @Autowired
    protected JdbcClient jdbc;

    protected RestClient http;
    protected long perf;
    protected long ga;

    @BeforeEach
    protected void createPerformanceOnSale() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(s -> true, (req, res) -> { }).build();
        var venue = admin("/api/admin/venues", Map.of("name", "Arena", "city", "HCM", "sections",
                List.of(Map.of("code", "GA", "name", "Standing", "kind", "GA", "capacity", CAPACITY),
                        Map.of("code", "VIP", "name", "VIP", "kind", "SEATED", "rows", ROWS, "seatsPerRow", SEATS_PER_ROW))));
        var event = admin("/api/admin/events", Map.of("name", "Concert", "organizer", "Org"));
        var view = admin("/api/admin/performances", Map.of("eventId", event.get("id"), "venueId", venue.get("id"),
                "startsAt", Instant.now().plusSeconds(86_400).toString(), "priceZones",
                List.of(Map.of("code", "GA", "name", "GA", "price", PRICE, "sectionCodes", List.of("GA")),
                        Map.of("code", "VIP", "name", "VIP", "price", VIP_PRICE, "sectionCodes", List.of("VIP")))));
        perf = ((Number) view.get("id")).longValue();
        ga = ((Number) ((List<Map>) view.get("gaInventories")).getFirst().get("gaInventoryId")).longValue();
        admin("/api/admin/performances/" + perf + "/sale-phases", Map.of("startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(3_600).toString(), "perUserLimit", 4));
    }

    protected Map admin(String path, Object body) {
        return http.post().uri(path).body(body).retrieve().body(Map.class);
    }

    protected ResponseEntity<Map> call(HttpMethod method, String path, long user, String key, Object body) {
        var request = http.method(method).uri(path).header("X-User-Id", String.valueOf(user))
                .header("Idempotency-Key", key);
        return (body == null ? request : request.body(body)).retrieve().toEntity(Map.class);
    }

    protected UUID hold(long user, int quantity) {
        var res = call(HttpMethod.POST, "/api/performances/" + perf + "/holds", user, UUID.randomUUID().toString(),
                Map.of("gaInventoryId", ga, "quantity", quantity));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("holdId"));
    }

    protected ResponseEntity<Map> checkout(UUID holdId, long user, String key) {
        return call(HttpMethod.POST, "/api/holds/" + holdId + "/checkout", user, key, null);
    }

    protected UUID order(UUID holdId, long user) {
        var res = checkout(holdId, user, UUID.randomUUID().toString());
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("orderId"));
    }

    protected ResponseEntity<Map> cancel(UUID orderId, long user) {
        return call(HttpMethod.POST, "/api/orders/" + orderId + "/cancel", user, "unused", null);
    }

    protected String orderStatus(UUID orderId) {
        return (String) call(HttpMethod.GET, "/api/orders/" + orderId, USER, "unused", null).getBody().get("status");
    }

    protected String holdStatus(UUID holdId, long user) {
        return (String) call(HttpMethod.GET, "/api/holds/" + holdId, user, "unused", null).getBody().get("status");
    }

    protected static void assertProblem(ResponseEntity<Map> res, int status, String type) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(status);
        assertThat(res.getBody().get("title")).isEqualTo(type);
    }

    protected static void await(String what, Callable<Boolean> condition) {
        Instant deadline = Instant.now().plusSeconds(20);
        try {
            while (!condition.call()) {
                assertThat(Instant.now()).as(what).isBefore(deadline);
                Thread.sleep(50);
            }
        } catch (Exception e) {
            throw new IllegalStateException(what, e);
        }
    }

    /** v3 ghi DB trễ, nên chờ tới khi đúng thay vì kiểm tra một lần. */
    protected void awaitConsistent(int available) {
        await("available = " + available + ", invariants ok", () -> {
            Map report = http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class);
            return Boolean.TRUE.equals(report.get("ok"))
                    && Integer.valueOf(available).equals(((List<Map>) report.get("ga")).getFirst().get("available"));
        });
    }

    /** Lùi hạn của đơn và hold, thay cho việc chờ. */
    protected void expiredSince(UUID orderId, Duration ago) {
        var at = java.sql.Timestamp.from(Instant.now().minus(ago));
        // Đơn trước, hold sau: ngược lại thì sweeper chạy vào giữa sẽ thấy hold quá hạn mà không đơn nào xin giữ, và thu vé của người đang trả tiền
        jdbc.sql("UPDATE orders SET expires_at = ? WHERE id = ?").params(at, orderId).update();
        await("hold is in the database", () -> jdbc.sql("""
                UPDATE hold SET expires_at = ? WHERE id = (SELECT hold_id FROM orders WHERE id = ?)""")
                .params(at, orderId).update() == 1);
    }

    /** Đơn đang chờ tiền về, vé đã nằm trong Postgres. */
    protected UUID payingOrder(UUID holdId, long user) {
        UUID id = order(holdId, user);
        orders.startPayment(id, user);
        awaitHoldInDatabase(holdId);
        return id;
    }

    protected void awaitHoldInDatabase(UUID holdId) {
        awaitConsistentLedger();
        assertThat(jdbc.sql("SELECT count(*) FROM hold WHERE id = ?").param(holdId).query(Long.class).single()).isEqualTo(1);
    }

    protected void awaitConsistentLedger() {
        await("ledger settled", () -> ((List<Map>) http.get().uri("/api/admin/invariants/{p}", perf).retrieve()
                .body(Map.class).get("redis")).stream().allMatch(r -> Integer.valueOf(0).equals(r.get("unsettled"))));
    }

    protected interface Step {
        Object run(int i) throws Exception;
    }

    protected static void concurrently(Step step, int n) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> all = java.util.stream.IntStream.range(0, n).mapToObj(i -> executor.submit(() -> {
                start.await();
                return step.run(i);
            })).toList();
            start.countDown();
            for (var f : all) {
                f.get();
            }
        }
    }

    protected static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
