package com.ticketing.remote;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.redpanda.RedpandaContainer;

import com.ticketing.RedisKafkaContainers;
import com.ticketing.TicketingPlatformApplication;
import com.ticketing.identity.OrganizerLookup;
import com.ticketing.inventory.HoldExpiryGuard;
import com.ticketing.inventory.HoldSettlement;
import com.ticketing.shared.Topics;

import tools.jackson.databind.json.JsonMapper;

/**
 * Ba service chạy thật, mỗi service một DB, nói chuyện qua HTTP và Kafka (ADR-0016). Request được chia theo đường dẫn giống
 * infra/gateway/nginx.conf. Lớp con chọn chiến lược trừ kho.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SuppressWarnings({ "rawtypes", "unchecked" })
abstract class SplitFlowTests {

    private static final long USER = 7;
    private static final int CAPACITY = 50;

    private final String strategy;
    private PostgreSQLContainer postgres;
    private GenericContainer<?> redis;
    private RedpandaContainer kafka;
    private ConfigurableApplicationContext core;
    private ConfigurableApplicationContext inventory;
    private ConfigurableApplicationContext queue;
    private JdbcClient coreDb;
    private JdbcClient inventoryDb;
    private final RestClient http = RestClient.builder().defaultStatusHandler(s -> true, (req, res) -> { }).build();
    private long perf;
    private long ga;

    SplitFlowTests(String strategy) {
        this.strategy = strategy;
    }

    @BeforeAll
    void startServices() throws Exception {
        postgres = new PostgreSQLContainer("postgres:18-alpine");
        redis = new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
        kafka = RedisKafkaContainers.newRedpanda();
        Stream.of(postgres, redis, kafka).parallel().forEach(GenericContainer::start);
        for (String db : List.of("core", "inventory", "queue")) {
            postgres.execInContainer("createdb", "-U", postgres.getUsername(), db);
        }
        int corePort = freePort();
        int inventoryPort = freePort();
        int queuePort = freePort();
        String[] urls = { "--ticketing.remote.core-url=http://localhost:" + corePort,
                "--ticketing.remote.inventory-url=http://localhost:" + inventoryPort,
                "--ticketing.remote.queue-url=http://localhost:" + queuePort };
        queue = start("queue", queuePort, urls);
        core = start("core", corePort, urls);
        inventory = start("inventory", inventoryPort, urls);
        coreDb = core.getBean(JdbcClient.class);
        inventoryDb = inventory.getBean(JdbcClient.class);
    }

    /** Chạy trước khi service khởi động. */
    protected void prepare(String service, GenericApplicationContext context) {
    }

    /** @return đơn đã trả tiền và chốt xong */
    protected final UUID buyOne() {
        UUID orderId = order(created(tryHold(1), "holdId"));
        pay(orderId);
        await("paid", () -> isPaid(orderId));
        return orderId;
    }

    private ConfigurableApplicationContext start(String service, int port, String[] urls) {
        return new SpringApplicationBuilder(TicketingPlatformApplication.class).web(WebApplicationType.SERVLET).profiles(service)
                .initializers(context -> prepare(service, (GenericApplicationContext) context))
                .run(Stream.concat(Stream.of(urls), Stream.of("--server.port=" + port,
                        "--spring.datasource.url=" + postgres.getJdbcUrl().replaceAll("/[^/?]+(\\?|$)", "/" + service + "$1"),
                        "--spring.datasource.username=" + postgres.getUsername(),
                        "--spring.datasource.password=" + postgres.getPassword(),
                        "--spring.data.redis.port=" + redis.getMappedPort(6379), "--spring.data.redis.host=" + redis.getHost(),
                        "--spring.kafka.bootstrap-servers=" + kafka.getBootstrapServers(),
                        "--ticketing.inventory.ga-strategy=" + strategy, "--ticketing.inventory.sweeper.interval=200ms",
                        "--ticketing.order.sweeper-interval=200ms", "--ticketing.waiting-room.refresh=200ms",
                        "--ticketing.waiting-room.tick=100ms", "--ticketing.payment.job-interval=500ms", "--ticketing.tickets.issuing=true", "--ticketing.tickets.issue-interval=100ms",
                        "--ticketing.notification.restock-interval=200ms"))
                        .toArray(String[]::new));
    }

    @AfterAll
    void stopServices() {
        Stream.of(inventory, core, queue).filter(c -> c != null).forEach(ConfigurableApplicationContext::close);
        Stream.of(kafka, redis, postgres).filter(c -> c != null).forEach(GenericContainer::stop);
    }

    /** Dưới 32768: từ đó trở lên hệ điều hành cấp cho kết nối tạm, nên cổng vừa thả ra có thể bị lấy mất trước khi service kịp mở. */
    private static int freePort() throws IOException {
        while (true) {
            int port = ThreadLocalRandom.current().nextInt(20_000, 32_000);
            try (var socket = new ServerSocket(port)) {
                return socket.getLocalPort();
            } catch (BindException taken) {
                // thử cổng khác
            }
        }
    }

    @BeforeEach
    void createPerformance() {
        createPerformance(Map.of("perUserLimit", 4));
    }

    private void createPerformance(Map<String, Object> phase) {
        long venue = id(post("/api/admin/venues", Map.of("name", "Arena", "city", "HCM", "sections",
                List.of(Map.of("code", "GA", "name", "Standing", "kind", "GA", "capacity", CAPACITY),
                        Map.of("code", "VIP", "name", "VIP", "kind", "SEATED", "rows", 2, "seatsPerRow", 5)))));
        long event = id(post("/api/admin/events", Map.of("name", "Concert", "organizer", "Org")));
        var view = post("/api/admin/performances", Map.of("eventId", event, "venueId", venue,
                "startsAt", Instant.now().plusSeconds(86_400).toString(), "priceZones",
                List.of(Map.of("code", "GA", "name", "GA", "price", 100_000, "sectionCodes", List.of("GA")),
                        Map.of("code", "VIP", "name", "VIP", "price", 300_000, "sectionCodes", List.of("VIP")))));
        perf = id(view);
        ga = ((Number) ((List<Map>) view.getBody().get("gaInventories")).getFirst().get("gaInventoryId")).longValue();
        var body = new java.util.HashMap<>(phase);
        body.put("startsAt", Instant.now().minusSeconds(60).toString());
        body.put("endsAt", Instant.now().plusSeconds(3_600).toString());
        assertThat(post("/api/admin/performances/" + perf + "/sale-phases", body).getStatusCode().value()).isEqualTo(201);
    }

    // ---------- gọi API ----------

    private String url(String path) {
        ConfigurableApplicationContext service = path.matches("/api/performances/\\d+/(holds|availability.*)")
                || path.matches("/api/holds/[^/]+") ? inventory
                : path.matches("/api/performances/\\d+/queue.*|/api/admin/performances/\\d+/waiting-room") ? queue : core;
        return "http://localhost:" + service.getEnvironment().getProperty("local.server.port") + path;
    }

    private ResponseEntity<Map> call(HttpMethod method, String path, long user, Object body, String... headers) {
        var request = http.method(method).uri(url(path)).header("X-User-Id", "" + user)
                .header("Idempotency-Key", UUID.randomUUID().toString());
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return (body == null ? request : request.body(body)).retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> post(String path, Object body) {
        return call(HttpMethod.POST, path, USER, body);
    }

    private static long id(ResponseEntity<Map> created) {
        assertThat(created.getStatusCode().value()).as("%s", created.getBody()).isEqualTo(201);
        return ((Number) created.getBody().get("id")).longValue();
    }

    private ResponseEntity<Map> tryHold(int quantity, String... headers) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER, Map.of("gaInventoryId", ga, "quantity", quantity),
                headers);
    }

    private UUID created(ResponseEntity<Map> res, String field) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get(field));
    }

    private UUID order(UUID holdId) {
        return created(post("/api/holds/" + holdId + "/checkout", null), "orderId");
    }

    /** Mở giao dịch và trả tiền ở cổng giả lập; webhook về sau. */
    private void pay(UUID orderId) {
        var payment = post("/api/orders/" + orderId + "/payments", null);
        assertThat(payment.getStatusCode().value()).as("%s", payment.getBody()).isEqualTo(200);
        assertThat(post(payment.getBody().get("redirectUrl") + "?outcome=SUCCESS", null).getStatusCode().value()).isEqualTo(200);
    }

    private String orderStatus(UUID orderId) {
        return (String) call(HttpMethod.GET, "/api/orders/" + orderId, USER, null).getBody().get("status");
    }

    /** Job phát vé chạy thật ở đây, nên đơn đã trả tiền sớm muộn cũng thành TICKET_ISSUED. */
    private boolean isPaid(UUID orderId) {
        return List.of("PAID", "TICKET_ISSUED").contains(orderStatus(orderId));
    }

    private String holdStatus(UUID holdId) {
        return (String) call(HttpMethod.GET, "/api/holds/" + holdId, USER, null).getBody().get("status");
    }

    private String paymentStatus(UUID orderId) {
        return coreDb.sql("SELECT status FROM payment WHERE order_id = ?").param(orderId).query(String.class).single();
    }

    protected final void await(String what, Callable<Boolean> condition) {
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

    private void awaitConsistent(int available) {
        await("available = " + available + ", invariants ok", () -> {
            Map report = call(HttpMethod.GET, "/api/admin/invariants/" + perf, USER, null).getBody();
            return Boolean.TRUE.equals(report.get("ok"))
                    && Integer.valueOf(available).equals(((List<Map>) report.get("ga")).getFirst().get("available"));
        });
    }

    /** Inventory "chết" với Kafka: lệnh nằm lại trong topic. */
    private void withInventoryNotListening(Runnable body) {
        var container = inventory.getBean(KafkaListenerEndpointRegistry.class).getListenerContainer("inventory-commands");
        container.stop();
        try {
            body.run();
        } finally {
            container.start();
        }
    }

    // ---------- mua vé ----------

    @Test
    void buysStandingAndSeatedTicketsAcrossServices() {
        UUID standing = created(tryHold(2), "holdId");
        UUID seated = created(call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER,
                Map.of("bestAvailable", Map.of("priceZoneId", seatZone(), "quantity", 2))), "holdId");
        for (UUID holdId : List.of(standing, seated)) {
            UUID orderId = order(holdId);
            pay(orderId);
            await("paid", () -> isPaid(orderId));
            assertThat(paymentStatus(orderId)).isEqualTo("SUCCEEDED");
            assertThat(holdStatus(holdId)).isEqualTo("CONVERTED");
        }
        assertThat(tryHold(1).getBody()).containsEntry("title", "limit-exceeded");
        awaitConsistent(CAPACITY - 2);
        assertThat(coreDb.sql("SELECT count(*) FROM outbox_event").query(Long.class).single()).isZero();
    }

    /** Giờ giữ vé đi từ inventory sang core cùng với vé, và luật giá cần sức chứa của cả vé đứng (inventory) lẫn ghế (core). */
    @Test
    void priceFollowsTheTimeOfTheHoldAcrossServices() {
        long zone = coreDb.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = 'GA'").param(perf).query(Long.class).single();
        UUID before = created(tryHold(1), "holdId");
        var rule = call(HttpMethod.PUT, "/api/admin/price-zones/" + zone + "/pricing-rule", USER, Map.of("minPrice", 50_000, "maxPrice", 200_000,
                "sellOutBy", Instant.now().plusSeconds(600).toString()));
        assertThat(rule.getBody()).containsEntry("capacity", CAPACITY);
        var changed = call(HttpMethod.PUT, "/api/admin/price-zones/" + zone + "/price", USER, Map.of("price", 60_000));
        Instant effective = Instant.parse((String) changed.getBody().get("effectiveAt"));
        await("effective", () -> Instant.now().isAfter(effective));
        UUID after = created(tryHold(1), "holdId");
        assertThat(call(HttpMethod.GET, "/api/orders/" + order(before), USER, null).getBody()).containsEntry("totalAmount", 100_000);
        assertThat(call(HttpMethod.GET, "/api/orders/" + order(after), USER, null).getBody()).containsEntry("totalAmount", 60_000);
        assertThat(call(HttpMethod.PUT, "/api/admin/price-zones/" + seatZone() + "/pricing-rule", USER, Map.of("minPrice", 50_000, "maxPrice", 900_000,
                "sellOutBy", Instant.now().plusSeconds(600).toString())).getBody()).containsEntry("capacity", 10);
        awaitConsistent(CAPACITY - 2);
    }

    /** Voucher, vé QR, soát vé và thông báo đều ở core; chỉ "còn vé không" là phải hỏi inventory. */
    @Test
    void afterSaleRunsAtCore() {
        String code = "SPLIT-" + perf;
        assertThat(post("/api/admin/vouchers", Map.of("code", code, "percentOff", 10, "total", 1, "startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(600).toString())).getStatusCode().value()).isEqualTo(201);
        UUID holdId = created(tryHold(1), "holdId");
        var order = post("/api/holds/" + holdId + "/checkout", Map.of("voucherCode", code));
        UUID orderId = created(order, "orderId");
        assertThat(order.getBody()).containsEntry("totalAmount", 90_000);
        pay(orderId);
        await("tickets issued", () -> orderStatus(orderId).equals("TICKET_ISSUED"));
        Map ticket = ((List<Map>) call(HttpMethod.GET, "/api/orders/" + orderId + "/tickets", USER, null).getBody().get("tickets")).getFirst();
        var answer = post("/api/gate/check-ins", Map.of("performanceId", perf, "device", "g1", "scans",
                List.of(Map.of("scanId", UUID.randomUUID().toString(), "qr", ticket.get("qr"), "admitted", false))));
        assertThat(((List<Map>) answer.getBody().get("results")).getFirst()).containsEntry("result", "ACCEPTED");
        await("confirmation sent", () -> mails("Vé của bạn đã sẵn sàng", "%" + orderId + "%") == 1);

        assertThat(call(HttpMethod.PUT, "/api/performances/" + perf + "/restock-watch", USER, null).getStatusCode().value()).isEqualTo(204);
        await("told about free tickets", () -> coreDb.sql("SELECT count(*) FROM notification WHERE dedup_key LIKE ? AND status = 'SENT'")
                .param("restock:" + perf + ":%").query(Long.class).single() == 1);
        awaitConsistent(CAPACITY - 1);
    }

    private long mails(String subject, String body) {
        return coreDb.sql("SELECT count(*) FROM mock_mail WHERE subject = ? AND body LIKE ?").params(subject, body).query(Long.class).single();
    }

    private long seatZone() {
        return coreDb.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = 'VIP'").param(perf).query(Long.class).single();
    }

    @Test
    void cancellingAnOrderReturnsTheTickets() {
        UUID holdId = created(tryHold(3), "holdId");
        UUID orderId = order(holdId);
        assertThat(call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, null).getBody()).containsEntry("title", "hold-in-checkout");
        withInventoryNotListening(() -> // inventory không nghe: huỷ vẫn được, vé về sau
                assertThat(post("/api/orders/" + orderId + "/cancel", null).getBody()).containsEntry("status", "CANCELLED"));
        await("released", () -> holdStatus(holdId).equals("RELEASED"));
        awaitConsistent(CAPACITY);
    }

    /** Trả vé và huỷ suất diễn quyết định ở core; kho ở inventory nhận lệnh qua Kafka, kể cả khi lúc đó nó đang chết. */
    @Test
    void ticketsAreReturnedAndTheShowIsCancelledAcrossServices() {
        String admin = "/api/admin/performances/" + perf;
        assertThat(call(HttpMethod.PUT, admin + "/refund-window", USER, Map.of("closesAt", Instant.now().plusSeconds(600).toString(), "feePercent", 0))
                .getStatusCode().value()).isEqualTo(200);
        UUID standing = order(created(tryHold(2), "holdId"));
        UUID seated = order(created(call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER,
                Map.of("bestAvailable", Map.of("priceZoneId", seatZone(), "quantity", 2))), "holdId"));
        for (UUID orderId : List.of(standing, seated)) {
            pay(orderId);
            await("tickets issued", () -> orderStatus(orderId).equals("TICKET_ISSUED"));
        }
        assertThat(tryHold(1).getBody()).containsEntry("title", "limit-exceeded");
        withInventoryNotListening(() -> {
            for (UUID orderId : List.of(standing, seated)) {
                Map ticket = ((List<Map>) call(HttpMethod.GET, "/api/orders/" + orderId + "/tickets", USER, null).getBody().get("tickets")).getFirst();
                var returned = post("/api/tickets/" + ticket.get("id") + "/refund", null);
                assertThat(returned.getStatusCode().value()).as("%s", returned.getBody()).isEqualTo(200);
            }
        });
        awaitConsistent(CAPACITY - 1);
        await("seat is free again", () -> inventoryDb.sql("SELECT count(*) FROM seat_inventory WHERE performance_id = ? AND status = 'SOLD'").param(perf)
                .query(Integer.class).single() == 1);
        assertThat(inventoryDb.sql("SELECT count(*) FROM returned_ticket r JOIN hold h ON h.id = r.hold_id WHERE h.performance_id = ?").param(perf)
                .query(Integer.class).single()).isEqualTo(2);
        UUID basket = created(tryHold(2), "holdId"); // hạn mức cũng được trả lại

        openRoom();
        await("gate closed", () -> "queue-required".equals(tryHold(1).getBody().get("title")));
        assertThat(post(admin + "/cancel", Map.of("reason", "Bão")).getStatusCode().value()).isEqualTo(202);
        await("nobody waits for a cancelled show", () -> call(HttpMethod.GET, "/api/performances/" + perf + "/queue/progress", USER, null).getStatusCode().value() == 404);
        assertThat(post("/api/holds/" + basket + "/checkout", null).getBody()).containsEntry("title", "performance-cancelled");
        await("everything refunded", () -> orderStatus(standing).equals("REFUNDED") && orderStatus(seated).equals("REFUNDED")
                && paymentStatus(standing).equals("REFUNDED") && paymentStatus(seated).equals("REFUNDED"));
        await("inventory stops selling", () -> "sale-not-open".equals(tryHold(1).getBody().get("title")));
    }

    // ---------- saga khi có sự cố ----------

    /** Tiền đã về mà inventory chưa trả lời: đơn chờ, không huỷ được, vé quá hạn cũng không bị thu hồi. Inventory sống lại thì bán. */
    @Test
    void paidOrderWaitsForInventoryAndKeepsItsTickets() {
        UUID holdId = created(tryHold(1), "holdId");
        UUID orderId = order(holdId);
        withInventoryNotListening(() -> {
            pay(orderId);
            await("confirming", () -> orderStatus(orderId).equals("CONFIRMING"));
            assertThat(paymentStatus(orderId)).isEqualTo("RECEIVED");
            assertThat(post("/api/orders/" + orderId + "/cancel", null).getBody()).containsEntry("title", "payment-in-progress");
            expire(orderId, holdId);
            sleep(1_000); // nhiều vòng sweeper ở cả hai service
            assertThat(orderStatus(orderId)).isEqualTo("CONFIRMING");
            assertThat(holdStatus(holdId)).isEqualTo("ACTIVE");
        });
        await("paid", () -> isPaid(orderId));
        assertThat(paymentStatus(orderId)).isEqualTo("SUCCEEDED");
        awaitConsistent(CAPACITY - 1);
    }

    /**
     * Thật ra hai hạn này luôn bằng nhau từ lúc tạo đơn. Ở đây phải sửa từng DB một, nên sửa khi cả hai còn ở tương lai rồi mới để chúng hết hạn
     * cùng lúc, nếu không sweeper chạy vào giữa sẽ thấy vé quá hạn mà đơn thì chưa. Sau đó mới lùi hẳn về quá khứ cho qua thời gian ân hạn.
     */
    private void expire(UUID orderId, UUID holdId) {
        // v3 ghi hold vào DB sau; chờ xong mới chọn hạn
        await("hold in database", () -> inventoryDb.sql("SELECT count(*) FROM hold WHERE id = ?").param(holdId).query(Integer.class).single() == 1);
        Instant soon = Instant.now().plusSeconds(1);
        setExpiry(orderId, holdId, soon);
        sleep(Duration.between(Instant.now(), soon).toMillis() + 100);
        setExpiry(orderId, holdId, Instant.now().minus(Duration.ofMinutes(10)));
    }

    private void setExpiry(UUID orderId, UUID holdId, Instant at) {
        var expiry = java.sql.Timestamp.from(at);
        inventoryDb.sql("UPDATE hold SET expires_at = ? WHERE id = ?").params(expiry, holdId).update();
        coreDb.sql("UPDATE orders SET expires_at = ? WHERE id = ?").params(expiry, orderId).update();
    }

    /**
     * Sweeper của inventory và danh sách hold phải giữ của core so hạn với cùng một thời điểm. Mỗi bên dùng đồng hồ của mình thì mạng chậm
     * hoặc đồng hồ lệch làm người đang trả tiền mất vé.
     */
    @Test
    void holdsBeingPaidAreKeptByTheClockOfTheSweeper() {
        UUID holdId = created(tryHold(1), "holdId");
        UUID orderId = order(holdId);
        assertThat(post("/api/orders/" + orderId + "/payments", null).getStatusCode().is2xxSuccessful()).isTrue();
        Instant expiry = inventoryExpiry(holdId);
        var guard = inventory.getBean(HoldExpiryGuard.class);
        assertThat(guard.holdsToKeep(expiry.minusSeconds(1))).doesNotContain(holdId);
        assertThat(guard.holdsToKeep(expiry.plusSeconds(1))).contains(holdId);
    }

    private Instant inventoryExpiry(UUID holdId) {
        await("hold in database", () -> inventoryDb.sql("SELECT count(*) FROM hold WHERE id = ?").param(holdId).query(Integer.class).single() == 1);
        return inventoryDb.sql("SELECT expires_at FROM hold WHERE id = ?").param(holdId).query(java.sql.Timestamp.class).single().toInstant();
    }

    @Test
    void moneyIsRefundedWhenTheTicketsAreGone() {
        UUID holdId = created(tryHold(2), "holdId");
        UUID orderId = order(holdId);
        withInventoryNotListening(() -> {
            pay(orderId);
            await("confirming", () -> orderStatus(orderId).equals("CONFIRMING"));
            inventory.getBean(HoldSettlement.class).releaseHold(holdId);
        });
        await("refunded", () -> paymentStatus(orderId).equals("REFUNDED"));
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");
        awaitConsistent(CAPACITY);
    }

    /** Kafka giao ít nhất một lần: lệnh và câu trả lời trùng, kể cả câu trả lời trái ngược đến muộn, không đổi kết quả. */
    @Test
    void duplicateMessagesChangeNothing() {
        UUID holdId = created(tryHold(1), "holdId");
        UUID orderId = order(holdId);
        pay(orderId);
        await("paid", () -> isPaid(orderId));
        var json = core.getBean(JsonMapper.class);
        KafkaTemplate<String, String> producer = core.getBean(KafkaTemplate.class);
        var topics = core.getBean(Topics.class);
        String again = json.writeValueAsString(new SagaMessages.Command(SagaMessages.Command.Type.CONFIRM_SALE, orderId, holdId, null, null));
        String release = json.writeValueAsString(new SagaMessages.Command(SagaMessages.Command.Type.RELEASE_HOLD, null, holdId, null, null));
        String no = json.writeValueAsString(new SagaMessages.Decision(orderId, false));
        for (int i = 0; i < 3; i++) {
            producer.send(topics.name(SagaMessages.COMMANDS), holdId.toString(), again).join();
            producer.send(topics.name(SagaMessages.COMMANDS), holdId.toString(), release).join();
            producer.send(topics.name(SagaMessages.DECISIONS), holdId.toString(), no).join();
        }
        // Một đơn khác đi qua cùng các topic sau đó: chứng tỏ các message trên đã không làm kẹt consumer.
        UUID next = order(created(tryHold(1), "holdId"));
        pay(next);
        await("next paid", () -> isPaid(next));
        sleep(500);
        assertThat(isPaid(orderId)).isTrue();
        assertThat(paymentStatus(orderId)).isEqualTo("SUCCEEDED");
        assertThat(holdStatus(holdId)).isEqualTo("CONVERTED");
        awaitConsistent(CAPACITY - 2);
    }

    /**
     * Message không bao giờ xử lý được (hỏng, hoặc nói về đơn mà core không còn, ví dụ DB vừa khôi phục từ bản sao lưu) thì bỏ qua. Thử lại
     * mãi sẽ chặn mọi đơn nằm sau nó.
     */
    @Test
    void aMessageThatCanNeverBeHandledDoesNotBlockTheOthers() {
        var json = core.getBean(JsonMapper.class);
        KafkaTemplate<String, String> producer = core.getBean(KafkaTemplate.class);
        var topics = core.getBean(Topics.class);
        String unknown = json.writeValueAsString(new SagaMessages.Decision(UUID.randomUUID(), true));
        for (int partition = 0; partition < 3; partition++) {
            producer.send(topics.name(SagaMessages.COMMANDS), partition, "broken", "not json").join();
            producer.send(topics.name(SagaMessages.DECISIONS), partition, "broken", "not json").join();
            producer.send(topics.name(SagaMessages.DECISIONS), partition, "unknown", unknown).join();
        }
        UUID orderId = order(created(tryHold(1), "holdId"));
        pay(orderId);
        await("paid", () -> isPaid(orderId));
        awaitConsistent(CAPACITY - 1);
    }

    /** Lệnh mất hẳn (ví dụ Kafka mất dữ liệu): đối soát gửi lại. */
    @Test
    void lostCommandIsSentAgain() {
        UUID holdId = created(tryHold(1), "holdId");
        UUID orderId = order(holdId);
        coreDb.sql("UPDATE orders SET status = 'CONFIRMING', updated_at = now() - interval '1 minute' WHERE id = ?").param(orderId).update();
        await("paid", () -> isPaid(orderId));
        awaitConsistent(CAPACITY - 1);
    }

    // ---------- đợt bán, phòng chờ, API nội bộ ----------

    @Test
    void presaleCodeEnteredAtCoreOpensTheSaleAtInventory() {
        createPerformance(Map.of("perUserLimit", 2, "kind", "PRESALE", "accessCode", "FAN-2026"));
        assertThat(tryHold(1).getBody()).containsEntry("title", "sale-access-required");
        long phase = coreDb.sql("SELECT id FROM sale_phase WHERE performance_id = ?").param(perf).query(Long.class).single();
        assertThat(post("/api/sale-phases/" + phase + "/access", Map.of("accessCode", "FAN-2026")).getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(tryHold(1).getStatusCode().value()).isEqualTo(201);
    }

    private void openRoom() {
        assertThat(call(HttpMethod.PUT, "/api/admin/performances/" + perf + "/waiting-room", USER, Map.of("opensAt",
                Instant.now().minusSeconds(1).toString(), "admitPerSecond", 10, "maxActive", 10, "passTtlSeconds", 60))
                .getStatusCode().value()).isEqualTo(204);
    }

    /** Tài khoản nằm ở core; token bị thu hồi thì inventory và queue cũng từ chối. */
    @Test
    void anEndedSessionIsRefusedByEveryService() {
        Map session = post("/api/auth/register", Map.of("email", "s" + System.nanoTime() + "@example.com", "password", "correct horse")).getBody();
        String authorization = "Bearer " + session.get("accessToken");
        String queueUrl = "/api/performances/" + perf + "/queue";
        assertThat(call(HttpMethod.GET, queueUrl, USER, null, "Authorization", authorization).getStatusCode().value()).isEqualTo(404);
        assertThat(tryHold(1, "Authorization", authorization).getStatusCode().value()).isEqualTo(201);
        assertThat(call(HttpMethod.POST, "/api/auth/logout-everywhere", USER, null, "Authorization", authorization).getStatusCode().value()).isEqualTo(204);
        await("refused at queue", () -> call(HttpMethod.GET, queueUrl, USER, null, "Authorization", authorization).getStatusCode().value() == 401);
        await("refused at inventory", () -> tryHold(1, "Authorization", authorization).getStatusCode().value() == 401);
    }

    /** Phòng chờ nằm ở queue, còn sự kiện của ai thì chỉ core biết. */
    @Test
    void queueAsksCoreWhoOwnsAnEvent() {
        long organizer = id(post("/api/admin/organizers", Map.of("name", "Org " + System.nanoTime())));
        var lookup = queue.getBean(OrganizerLookup.class);
        assertThat(lookup.organizerOf(OrganizerLookup.Kind.PERFORMANCE, perf)).isEmpty();
        long event = ((Number) call(HttpMethod.GET, "/api/performances/" + perf, USER, null).getBody().get("eventId")).longValue();
        assertThat(call(HttpMethod.PUT, "/api/admin/events/" + event + "/organizer", USER, Map.of("organizerId", organizer)).getStatusCode().value()).isEqualTo(200);
        assertThat(lookup.organizerOf(OrganizerLookup.Kind.PERFORMANCE, perf)).contains(organizer);
        assertThat(lookup.organizerOf(OrganizerLookup.Kind.PERFORMANCE, 987_654_321)).isEmpty();
        assertThat(core.getBean(OrganizerLookup.class).organizerOf(OrganizerLookup.Kind.EVENT, event)).contains(organizer);
    }

    @Test
    void waitingRoomAtQueueGuardsHoldsAtInventory() {
        openRoom();
        await("gate closed", () -> "queue-required".equals(tryHold(5).getBody().get("title"))); // 5 > giới hạn: không bao giờ giữ được vé
        String queueUrl = "/api/performances/" + perf + "/queue";
        call(HttpMethod.POST, queueUrl, USER, null);
        await("admitted", () -> "ADMITTED".equals(call(HttpMethod.GET, queueUrl, USER, null).getBody().get("state")));
        String pass = (String) call(HttpMethod.GET, queueUrl, USER, null).getBody().get("pass");
        assertThat(tryHold(1, "X-Queue-Pass", pass).getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void internalApiNeedsTheSharedToken() {
        for (var service : List.of(core, inventory, queue)) {
            String base = "http://localhost:" + service.getEnvironment().getProperty("local.server.port");
            for (String path : List.of("/internal/holds-to-keep", "/internal/waiting-rooms", "/internal/performances/1/ga")) {
                assertThat(http.get().uri(base + path).retrieve().toBodilessEntity().getStatusCode().value()).isIn(403, 404);
            }
        }
        assertThat(http.get().uri(url("/internal/holds-to-keep")).header("X-Internal-Token", "wrong").retrieve().toBodilessEntity()
                .getStatusCode().value()).isEqualTo(403);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
