package com.ticketing.order.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;

import com.ticketing.TestcontainersConfiguration;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.order.OrderApi;
import com.ticketing.order.OrderApi.PaymentOutcome;
import com.ticketing.shared.BusinessException;

/** Luồng đơn: hold → checkout → thanh toán / huỷ / hết hạn. Chạy trên chiến lược mặc định và v3 (lớp con). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = { "ticketing.inventory.hold-ttl=1h", "ticketing.inventory.sweeper.interval=200ms",
        "ticketing.order.sweeper-interval=200ms", "ticketing.order.payment-grace=2m" })
@SuppressWarnings({ "unchecked", "rawtypes" })
abstract class OrderFlowTests {

    private static final int CAPACITY = 100;
    private static final long PRICE = 1_500_000;
    private static final long USER = 1;

    @LocalServerPort
    int port;
    @Autowired
    OrderApi orders;
    @Autowired
    InventoryApi inventory;
    @Autowired
    JdbcClient jdbc;

    private RestClient http;
    long perf;
    long ga;

    @BeforeEach
    void createPerformanceOnSale() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(s -> true, (req, res) -> { }).build();
        var venue = admin("/api/admin/venues", Map.of("name", "Arena", "city", "HCM", "sections",
                List.of(Map.of("code", "GA", "name", "Standing", "kind", "GA", "capacity", CAPACITY))));
        var event = admin("/api/admin/events", Map.of("name", "Concert", "organizer", "Org"));
        var view = admin("/api/admin/performances", Map.of("eventId", event.get("id"), "venueId", venue.get("id"),
                "startsAt", Instant.now().plusSeconds(86_400).toString(), "priceZones",
                List.of(Map.of("code", "GA", "name", "GA", "price", PRICE, "sectionCodes", List.of("GA")))));
        perf = ((Number) view.get("id")).longValue();
        ga = ((Number) ((List<Map>) view.get("gaInventories")).getFirst().get("gaInventoryId")).longValue();
        admin("/api/admin/performances/" + perf + "/sale-phases", Map.of("startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(3_600).toString(), "perUserLimit", 4));
    }

    private Map admin(String path, Object body) {
        return http.post().uri(path).body(body).retrieve().body(Map.class);
    }

    private ResponseEntity<Map> call(HttpMethod method, String path, long user, String key, Object body) {
        var request = http.method(method).uri(path).header("X-User-Id", String.valueOf(user))
                .header("Idempotency-Key", key);
        return (body == null ? request : request.body(body)).retrieve().toEntity(Map.class);
    }

    UUID hold(long user, int quantity) {
        var res = call(HttpMethod.POST, "/api/performances/" + perf + "/holds", user, UUID.randomUUID().toString(),
                Map.of("gaInventoryId", ga, "quantity", quantity));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("holdId"));
    }

    private ResponseEntity<Map> checkout(UUID holdId, long user, String key) {
        return call(HttpMethod.POST, "/api/holds/" + holdId + "/checkout", user, key, null);
    }

    UUID order(UUID holdId, long user) {
        var res = checkout(holdId, user, UUID.randomUUID().toString());
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("orderId"));
    }

    private ResponseEntity<Map> cancel(UUID orderId, long user) {
        return call(HttpMethod.POST, "/api/orders/" + orderId + "/cancel", user, "unused", null);
    }

    String orderStatus(UUID orderId) {
        return (String) call(HttpMethod.GET, "/api/orders/" + orderId, USER, "unused", null).getBody().get("status");
    }

    private String holdStatus(UUID holdId, long user) {
        return (String) call(HttpMethod.GET, "/api/holds/" + holdId, user, "unused", null).getBody().get("status");
    }

    private static void assertProblem(ResponseEntity<Map> res, int status, String type) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(status);
        assertThat(res.getBody().get("title")).isEqualTo(type);
    }

    static void await(String what, Callable<Boolean> condition) {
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
    void awaitConsistent(int available) {
        await("available = " + available + ", invariants ok", () -> {
            Map report = http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class);
            return Boolean.TRUE.equals(report.get("ok"))
                    && Integer.valueOf(available).equals(((List<Map>) report.get("ga")).getFirst().get("available"));
        });
    }

    /** Lùi hạn của đơn và hold, thay cho việc chờ. */
    void expiredSince(UUID orderId, Duration ago) {
        var at = java.sql.Timestamp.from(Instant.now().minus(ago));
        await("hold is in the database", () -> jdbc.sql("""
                UPDATE hold SET expires_at = ? WHERE id = (SELECT hold_id FROM orders WHERE id = ?)""")
                .params(at, orderId).update() == 1);
        jdbc.sql("UPDATE orders SET expires_at = ? WHERE id = ?").params(at, orderId).update();
    }

    /** Đơn đang chờ tiền về, vé đã nằm trong Postgres. */
    UUID payingOrder(UUID holdId, long user) {
        UUID id = order(holdId, user);
        orders.startPayment(id, user);
        awaitHoldInDatabase(holdId);
        return id;
    }

    void awaitHoldInDatabase(UUID holdId) {
        awaitConsistentLedger();
        assertThat(jdbc.sql("SELECT count(*) FROM hold WHERE id = ?").param(holdId).query(Long.class).single()).isEqualTo(1);
    }

    private void awaitConsistentLedger() {
        await("ledger settled", () -> ((List<Map>) http.get().uri("/api/admin/invariants/{p}", perf).retrieve()
                .body(Map.class).get("redis")).stream().allMatch(r -> Integer.valueOf(0).equals(r.get("unsettled"))));
    }

    // ---------- checkout ----------

    @Test
    void checkoutPricesTheHoldAndIsIdempotent() {
        UUID holdId = hold(USER, 3);
        var first = checkout(holdId, USER, "co-" + holdId);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertThat(first.getBody()).containsEntry("status", "RESERVED").containsEntry("currency", "VND");
        assertThat(((Number) first.getBody().get("totalAmount")).longValue()).isEqualTo(3 * PRICE);

        var replay = checkout(holdId, USER, "co-" + holdId);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        var otherKey = checkout(holdId, USER, "co2-" + holdId); // tải lại trang: vẫn là đơn đó
        assertThat(otherKey.getStatusCode().value()).isEqualTo(200);
        assertThat(Set.of(first.getBody().get("orderId"))).contains(replay.getBody().get("orderId"),
                otherKey.getBody().get("orderId"));

        assertProblem(checkout(hold(USER, 1), USER, "co-" + holdId), 409, "idempotency-key-reused");
        assertProblem(checkout(holdId, 2, "co-other-user"), 404, "not-found");
    }

    @Test
    void holdInCheckoutCanOnlyBeGivenBackByCancellingTheOrder() {
        UUID holdId = hold(USER, 4);
        UUID orderId = order(holdId, USER);
        assertProblem(call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, "unused", null), 409, "hold-in-checkout");
        assertProblem(cancel(orderId, 2), 404, "not-found");

        assertThat(cancel(orderId, USER).getBody()).containsEntry("status", "CANCELLED");
        assertThat(cancel(orderId, USER).getStatusCode().value()).isEqualTo(200);
        assertThat(holdStatus(holdId, USER)).isEqualTo("RELEASED");
        hold(USER, 4); // quota cũng được trả
        awaitConsistent(CAPACITY - 4);
        assertThatThrownBy(() -> orders.startPayment(orderId, USER)).isInstanceOf(BusinessException.class);
    }

    @Test
    void endedHoldCannotBeCheckedOut() {
        UUID holdId = hold(USER, 1);
        call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, "unused", null);
        assertProblem(checkout(holdId, USER, "ended-" + holdId), 410, "hold-expired");
    }

    /** Checkout song song với huỷ hold: hoặc có đúng một đơn và vé còn giữ, hoặc vé đã trả và không có đơn nào. */
    @Test
    void parallelCheckoutsAndReleaseLeaveNoOrderWithoutTickets() throws Exception {
        for (int round = 0; round < 15; round++) {
            long user = 100 + round;
            UUID holdId = hold(user, 1);
            Set<Object> orderIds = ConcurrentHashMap.newKeySet();
            Set<Integer> statuses = ConcurrentHashMap.newKeySet();
            concurrently(i -> {
                if (i % 4 == 3) {
                    return call(HttpMethod.DELETE, "/api/holds/" + holdId, user, "unused", null).getStatusCode().value();
                }
                var res = checkout(holdId, user, "race-" + holdId + "-" + i);
                statuses.add(res.getStatusCode().value());
                if (res.getStatusCode().is2xxSuccessful()) {
                    orderIds.add(res.getBody().get("orderId"));
                }
                return null;
            }, 8);
            if (holdStatus(holdId, user).equals("ACTIVE")) {
                assertThat(orderIds).hasSize(1);
                assertThat(statuses).isSubsetOf(200, 201);
            } else {
                assertThat(orderIds).isEmpty();
                assertThat(statuses).containsOnly(410);
            }
        }
    }

    // ---------- thanh toán ----------

    @Test
    void paidOrderSellsTheTicketsOnce() {
        UUID holdId = hold(USER, 2);
        UUID orderId = payingOrder(holdId, USER);
        assertThat(orders.startPayment(orderId, USER).amount()).isEqualTo(2 * PRICE); // gọi lại không hỏng
        assertProblem(cancel(orderId, USER), 409, "payment-in-progress");

        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID); // webhook trùng
        orders.paymentFailed(orderId); // thông báo thất bại đến muộn không phá đơn đã trả tiền
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        assertThat(holdStatus(holdId, USER)).isEqualTo("CONVERTED");
        assertProblem(cancel(orderId, USER), 409, "order-not-cancellable");

        expiredSince(orderId, Duration.ofMinutes(10)); // vé đã bán không bị sweeper thu hồi
        sleep(600);
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        awaitConsistent(CAPACITY - 2);
    }

    @Test
    void failedPaymentCanBeRetriedOrCancelled() {
        UUID orderId = payingOrder(hold(USER, 1), USER);
        orders.paymentFailed(orderId);
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_FAILED");
        orders.startPayment(orderId, USER);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);

        UUID second = payingOrder(hold(USER, 1), USER);
        orders.paymentFailed(second);
        assertThat(cancel(second, USER).getBody()).containsEntry("status", "CANCELLED");
        assertThat(orders.paymentSucceeded(second)).isEqualTo(PaymentOutcome.TOO_LATE); // tiền về sau khi huỷ
        awaitConsistent(CAPACITY - 1);
    }

    // ---------- hết hạn ----------

    @Test
    void unpaidOrderExpiresWithItsHold() {
        UUID holdId = hold(USER, 2);
        UUID orderId = order(holdId, USER);
        expiredSince(orderId, Duration.ofSeconds(1));
        await("order expired", () -> orderStatus(orderId).equals("EXPIRED"));
        assertThatThrownBy(() -> orders.startPayment(orderId, USER))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.type()).isEqualTo("order-expired"));
        awaitConsistent(CAPACITY);
    }

    @Test
    void ticketsAreKeptDuringPaymentGraceAndGivenBackAfterIt() {
        UUID holdId = hold(USER, 1);
        UUID orderId = payingOrder(holdId, USER);
        expiredSince(orderId, Duration.ofSeconds(90));
        sleep(1_000); // nhiều vòng sweeper
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_PROCESSING");
        assertThat(holdStatus(holdId, USER)).isEqualTo("ACTIVE");

        UUID paidInGrace = payingOrder(hold(USER, 1), USER);
        expiredSince(paidInGrace, Duration.ofSeconds(90));
        assertThat(orders.paymentSucceeded(paidInGrace)).isEqualTo(PaymentOutcome.PAID);

        expiredSince(orderId, Duration.ofSeconds(121));
        await("order expired", () -> orderStatus(orderId).equals("EXPIRED"));
        awaitConsistent(CAPACITY - 1);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.TOO_LATE);
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");
    }

    /** Tiền về đúng lúc đơn hết hạn. Kết quả trả cho payment phải khớp trạng thái đơn, nếu không sẽ hoàn nhầm tiền. */
    @Test
    void paymentRacingWithExpiryAgreesWithOrderStatus() throws Exception {
        UUID[] ids = new UUID[24];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = order(hold(200 + i, 1), 200 + i);
            orders.startPayment(ids[i], 200 + i);
        }
        awaitConsistentLedger();
        Map<UUID, Set<PaymentOutcome>> outcomes = new ConcurrentHashMap<>();
        concurrently(i -> {
            UUID id = ids[i / 3];
            if (i % 3 == 0) {
                expiredSince(id, Duration.ofMinutes(3));
            } else {
                Thread.sleep(i * 7L % 400); // rải quanh các vòng sweeper 200ms
                outcomes.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet()).add(orders.paymentSucceeded(id));
            }
            return null;
        }, ids.length * 3);
        int paid = 0;
        for (UUID id : ids) {
            assertThat(outcomes.get(id)).hasSize(1); // hai webhook của một đơn nhận cùng kết quả
            boolean ok = outcomes.get(id).contains(PaymentOutcome.PAID);
            String status = jdbc.sql("SELECT status FROM orders WHERE id = ?").param(id).query(String.class).single();
            assertThat(status).isEqualTo(ok ? "PAID" : "EXPIRED");
            paid += ok ? 1 : 0;
        }
        awaitConsistent(CAPACITY - paid);
    }

    /** Vé đã chuyển sang bán nhưng bước ghi PAID bị mất (v3: Redis xong, commit DB hỏng) → sweeper hoàn tất đơn. */
    @Test
    void soldTicketsWithUnfinishedOrderAreCompletedInsteadOfExpired() {
        UUID holdId = hold(USER, 1);
        UUID orderId = payingOrder(holdId, USER);
        assertThat(inventory.confirmSale(holdId)).isTrue();
        expiredSince(orderId, Duration.ofMinutes(3));
        await("order completed", () -> orderStatus(orderId).equals("PAID"));
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);
        awaitConsistent(CAPACITY - 1);
    }

    interface Step {
        Object run(int i) throws Exception;
    }

    private static void concurrently(Step step, int n) throws Exception {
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

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
