package com.ticketing.region;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import com.ticketing.TicketingPlatformApplication;
import com.ticketing.identity.UserDirectory;
import com.ticketing.shared.Ids;

/**
 * Một cụm ở hai vùng (ADR-0024): hai Postgres sao chép thật, mỗi bên một app. Test cuối cùng nâng bản sao lên làm chủ, nên thứ tự là cố định.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@SuppressWarnings({ "rawtypes", "unchecked" })
class RegionFlowTests {

    private static final int CELL = 3;
    private static final long USER = 7;
    private static final long BUYER = 8;

    private final Network network = Network.newNetwork();
    private final PostgreSQLContainer primaryDb = new PostgreSQLContainer("postgres:18-alpine").withNetwork(network).withNetworkAliases("primary")
            .withCopyFileToContainer(infra("postgres.conf"), "/etc/postgresql/postgres.conf")
            .withCopyFileToContainer(infra("allow-replication.sh"), "/docker-entrypoint-initdb.d/allow-replication.sh")
            .withCommand("postgres", "-c", "config_file=/etc/postgresql/postgres.conf", "-c", "wal_sender_timeout=2s");
    private final GenericContainer<?> standbyDb = new GenericContainer<>("postgres:18-alpine").withNetwork(network).withExposedPorts(5432)
            .withCopyFileToContainer(infra("postgres.conf"), "/etc/postgresql/postgres.conf").withCopyFileToContainer(infra("standby.sh"), "/standby.sh")
            .withCreateContainerCmdModifier(c -> c.withUser("postgres").withEntrypoint("/standby.sh"))
            .withCommand("-c", "config_file=/etc/postgresql/postgres.conf")
            .withEnv(Map.of("PRIMARY_HOST", "primary", "POSTGRES_USER", "test", "POSTGRES_PASSWORD", "test"))
            .waitingFor(Wait.forLogMessage(".*started streaming WAL.*", 1));

    private ConfigurableApplicationContext home;
    private ConfigurableApplicationContext away;
    private JdbcClient homeDb;
    private JdbcClient awayDb;
    private final RestClient http = RestClient.builder().defaultStatusHandler(s -> true, (req, res) -> { }).build();
    private long perf;
    private long ga;

    private static MountableFile infra(String file) {
        return MountableFile.forHostPath("infra/region/" + file, 0755);
    }

    @BeforeAll
    void startBothRegions() {
        primaryDb.start();
        home = start(primaryDb.getJdbcUrl()); // migrate xong rồi mới tạo bản sao
        homeDb = home.getBean(JdbcClient.class);
        standbyDb.start();
        waitForCopies(true);
        // Bản app mới tới vùng bản sao trước khi vùng chủ migrate: vẫn phải khởi động được, không được tự migrate
        homeDb.sql("DELETE FROM flyway_schema_history WHERE installed_rank = (SELECT max(installed_rank) FROM flyway_schema_history)").update();
        home.getBean(Standby.class).awaitCopied();
        away = start("jdbc:postgresql://" + standbyDb.getHost() + ":" + standbyDb.getMappedPort(5432) + "/test");
        awayDb = away.getBean(JdbcClient.class);
    }

    @AfterAll
    void stop() {
        Ids.useCell(0); // biến chung của cả tiến trình test
        Stream.of(away, home).filter(c -> c != null).forEach(ConfigurableApplicationContext::close);
        standbyDb.stop();
        primaryDb.stop();
        network.close();
    }

    private ConfigurableApplicationContext start(String dbUrl) {
        return new SpringApplicationBuilder(TicketingPlatformApplication.class).web(WebApplicationType.SERVLET).run("--server.port=0",
                "--spring.datasource.url=" + dbUrl, "--spring.datasource.username=test", "--spring.datasource.password=test",
                "--ticketing.region.cell=" + CELL, "--ticketing.region.copy-timeout=2s", "--ticketing.tickets.issuing=true", "--ticketing.tickets.issue-interval=100ms",
                "--ticketing.inventory.sweeper.interval=200ms", "--ticketing.order.sweeper-interval=200ms", "--ticketing.payment.job-interval=300ms", "--ticketing.resale.payout-interval=200ms",
                "--ticketing.inventory.seats.availability-cache=0s");
    }

    private void waitForCopies(boolean on) {
        homeDb.sql("ALTER SYSTEM SET synchronous_standby_names = '%s'".formatted(on ? "*" : "")).update();
        homeDb.sql("SELECT pg_reload_conf()").query(Boolean.class).single();
    }

    @BeforeEach
    void createPerformance() {
        if (!home.isActive()) {
            return;
        }
        long venue = id(admin("/api/admin/venues", Map.of("name", "Arena", "city", "HCM", "sections",
                List.of(Map.of("code", "GA", "name", "Standing", "kind", "GA", "capacity", 50)))));
        long event = id(admin("/api/admin/events", Map.of("name", "Concert", "organizer", "Org")));
        var view = admin("/api/admin/performances", Map.of("eventId", event, "venueId", venue, "startsAt", Instant.now().plusSeconds(86_400).toString(),
                "priceZones", List.of(Map.of("code", "GA", "name", "GA", "price", 100_000, "sectionCodes", List.of("GA")))));
        perf = id(view);
        ga = ((Number) ((List<Map>) view.getBody().get("gaInventories")).getFirst().get("gaInventoryId")).longValue();
        admin("/api/admin/performances/" + perf + "/sale-phases", Map.of("startsAt", Instant.now().minusSeconds(60).toString(), "endsAt",
                Instant.now().plusSeconds(3_600).toString(), "perUserLimit", 4));
        await("standby caught up", () -> awayDb.sql("SELECT count(*) FROM sale_phase WHERE performance_id = ?").param(perf).query(Long.class).single() == 1);
    }

    // ---------- tiện ích ----------

    private ResponseEntity<Map> call(ConfigurableApplicationContext app, HttpMethod method, String path, Object body) {
        return call(app, USER, method, path, body);
    }

    private ResponseEntity<Map> call(ConfigurableApplicationContext app, long user, HttpMethod method, String path, Object body) {
        var request = http.method(method).uri("http://localhost:" + app.getEnvironment().getProperty("local.server.port") + path)
                .header("X-User-Id", "" + user).header("Idempotency-Key", UUID.randomUUID().toString());
        return (body == null ? request : request.body(body)).retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> admin(String path, Object body) {
        return call(home, HttpMethod.POST, path, body);
    }

    private static long id(ResponseEntity<Map> created) {
        assertThat(created.getStatusCode().value()).as("%s", created.getBody()).isEqualTo(201);
        return ((Number) created.getBody().get("id")).longValue();
    }

    private UUID hold(ConfigurableApplicationContext app) {
        var res = call(app, HttpMethod.POST, "/api/performances/" + perf + "/holds", Map.of("gaInventoryId", ga, "quantity", 1));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("holdId"));
    }

    private UUID order(ConfigurableApplicationContext app) {
        var res = call(app, HttpMethod.POST, "/api/holds/" + hold(app) + "/checkout", null);
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("orderId"));
    }

    private ResponseEntity<Map> startPayment(ConfigurableApplicationContext app, UUID orderId) {
        return call(app, HttpMethod.POST, "/api/orders/" + orderId + "/payments", null);
    }

    private void pay(ConfigurableApplicationContext app, ResponseEntity<Map> payment) {
        assertThat(payment.getStatusCode().value()).as("%s", payment.getBody()).isEqualTo(200);
        assertThat(call(app, HttpMethod.POST, payment.getBody().get("redirectUrl") + "?outcome=SUCCESS", null).getStatusCode().value()).isEqualTo(200);
    }

    private static String status(JdbcClient db, UUID orderId) {
        return db.sql("SELECT status FROM orders WHERE id = ?").param(orderId).query(String.class).optional().orElse("none");
    }

    private static void problem(ResponseEntity<Map> res, int status, String title) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(status);
        assertThat(res.getBody()).containsEntry("title", title);
    }

    private static void await(String what, Callable<Boolean> condition) {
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

    /** Vài giây đầu: vùng kia đã im lặng mà chưa ai biết. Lúc này chỉ có việc chờ xác nhận mới chặn được. */
    private void beforeSilenceIsNoticed(Runnable body) {
        var docker = standbyDb.getDockerClient();
        docker.pauseContainerCmd(standbyDb.getContainerId()).exec();
        try {
            assertThat(home.getBean(Standby.class).isReachable()).isTrue();
            body.run();
        } finally {
            docker.unpauseContainerCmd(standbyDb.getContainerId()).exec();
        }
        await("standby is back", () -> home.getBean(Standby.class).isReachable());
    }

    /** Vùng kia đứng hình: kết nối không đứt nhưng không trả lời, như lúc đường mạng giữa hai vùng bị cắt. */
    private void withOtherRegionSilent(Runnable body) {
        var docker = standbyDb.getDockerClient();
        docker.pauseContainerCmd(standbyDb.getContainerId()).exec();
        try {
            await("silence noticed", () -> !home.getBean(Standby.class).isReachable());
            body.run();
        } finally {
            docker.unpauseContainerCmd(standbyDb.getContainerId()).exec();
        }
        await("standby is back", () -> home.getBean(Standby.class).isReachable());
    }

    // ---------- ID ----------

    @Test
    @Order(1)
    void everyIdSaysWhichCellItBelongsTo() {
        assertThat(perf).isBetween(3_000_000_000_001L, 3_000_000_999_999L);
        assertThat(Ids.cellOf(perf)).isEqualTo(CELL);
        UUID id = order(home);
        assertThat(id.toString()).matches("[0-9a-f]{8}-[0-9a-f]{4}-803[0-9a-f]-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
        assertThat(Ids.cellOf(id)).isEqualTo(CELL);
        assertThat(homeDb.sql("SELECT count(*) FROM pg_sequences WHERE last_value < 3000000000000 AND schemaname = 'public'").query(Long.class).single()).isZero();
    }

    // ---------- bản sao ----------

    @Test
    @Order(1)
    void theCopyServesReadersButRefusesWriters() {
        for (String path : List.of("", "/seat-map", "/availability", "/prices")) {
            assertThat(call(away, HttpMethod.GET, "/api/performances/" + perf + path, null).getStatusCode().value()).as(path).isEqualTo(200);
        }
        hold(home);
        await("copy shows the hold", () -> {
            var ga = (List<Map>) call(away, HttpMethod.GET, "/api/performances/" + perf + "/availability", null).getBody().get("ga");
            return ga.getFirst().get("available").equals(49);
        });
        problem(call(away, HttpMethod.POST, "/api/performances/" + perf + "/holds", Map.of("gaInventoryId", ga, "quantity", 1)), 503, "read-only-region");
    }

    /** Người đang mở trang ở vùng xa thấy số vé đổi mà không phải tải lại. */
    @Test
    @Order(1)
    void viewersOfTheCopySeeTicketsGo() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + away.getEnvironment().getProperty("local.server.port")
                + "/api/performances/" + perf + "/availability/stream")).build();
        var client = HttpClient.newHttpClient();
        try {
            var lines = client.send(request, HttpResponse.BodyHandlers.ofLines()).body();
            var seen = CompletableFuture.supplyAsync(() -> lines.anyMatch(l -> l.contains("\"available\":49")));
            sleep(Duration.ofMillis(300)); // đã có bản đầu với 50 vé
            hold(home);
            assertThat(seen.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            client.shutdownNow(); // không dùng close(): nó chờ stream kết thúc, mà stream này không bao giờ kết thúc
        }
    }

    /** Job hoàn tiền gọi cổng trước khi ghi DB: chạy ở bản sao là tiền ra khỏi túi mà không ai ghi lại. */
    @Test
    @Order(1)
    void jobsRunOnlyInTheHomeRegion() {
        assertThat(home.getBean(DatabaseRole.class).isPrimary()).isTrue();
        assertThat(away.getBean(DatabaseRole.class).isPrimary()).isFalse();
        UUID id = order(home);
        pay(home, startPayment(home, id));
        await("tickets reach the copy", () -> "TICKET_ISSUED".equals(status(awayDb, id)));
        assertThat(meter(home, "ticketing.tickets.issued")).isPositive();
        assertThat(meter(away, "ticketing.tickets.issued")).isZero();
        // Job nào lỡ chạy ở bản sao thì vỡ ngay vì database chỉ đọc
        var jobs = away.getBeansOfType(ScheduledTaskHolder.class).values().stream().flatMap(h -> h.getScheduledTasks().stream()).toList();
        assertThat(jobs).hasSizeGreaterThan(5).allSatisfy(job -> assertThatCode(() -> job.getTask().getRunnable().run()).as("%s", job).doesNotThrowAnyException());
    }

    private static double meter(ConfigurableApplicationContext app, String name) {
        return app.getBean(io.micrometer.core.instrument.MeterRegistry.class).counter(name).count();
    }

    // ---------- chờ vùng kia ----------

    @Test
    @Order(1)
    void awaitCopiedReturnsOnlyWhenTheCopyHasEverything() throws Exception {
        var standby = home.getBean(Standby.class);
        homeDb.sql("CREATE TABLE IF NOT EXISTS lab (n INT PRIMARY KEY)").update();
        standby.awaitCopied();
        // Bản sao nhận WAL nhưng áp dụng sau một chút, nên hỏi vị trí đã nhận chứ không hỏi bảng
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var all = IntStream.range(0, 200).mapToObj(i -> workers.submit(() -> {
                homeDb.sql("INSERT INTO lab VALUES (?)").param(i).update();
                String mine = homeDb.sql("SELECT pg_current_wal_lsn()::text").query(String.class).single();
                standby.awaitCopied();
                assertThat(awayDb.sql("SELECT pg_last_wal_receive_lsn() >= ?::pg_lsn").param(mine).query(Boolean.class).single()).isTrue();
                return null;
            })).toList();
            for (var f : all) {
                f.get();
            }
        }
        assertThatThrownBy(() -> home.getBean(TransactionTemplate.class).executeWithoutResult(s -> standby.awaitCopied())).isInstanceOf(IllegalStateException.class);
    }

    /** Vùng chủ bị cô lập vẫn giữ vé được, nhưng không nhận tiền, không phát vé và không hoàn tiền: vùng kia có thể đã lên thay. */
    @Test
    @Order(2)
    void anIsolatedRegionDoesNothingThatCannotBeUndone() {
        UUID unpaid = order(home);
        UUID paid = order(home);
        var payment = startPayment(home, paid);
        UUID refund = refundPending();
        UUID[] during = new UUID[1];
        withOtherRegionSilent(() -> {
            during[0] = order(home);
            problem(startPayment(home, during[0]), 503, "other-region-unreachable");
            Instant asked = Instant.now();
            problem(startPayment(home, unpaid), 503, "other-region-unreachable");
            assertThat(Duration.between(asked, Instant.now())).as("đã biết là không ai trả lời thì từ chối ngay").isLessThan(Duration.ofSeconds(1));
            pay(home, payment); // khách đã mở trang thanh toán từ trước
            await("money is recorded", () -> "PAID".equals(status(homeDb, paid)));
            homeDb.sql("UPDATE payment SET status = 'REFUND_PENDING' WHERE id = ?").param(refund).update();
            sleep(Duration.ofSeconds(1)); // các job chạy vài lượt
            assertThat(status(homeDb, paid)).isEqualTo("PAID");
            assertThat(gatewayStatus(refund)).isEqualTo("SUCCEEDED");
        });
        await("ticket is issued", () -> "TICKET_ISSUED".equals(status(homeDb, paid)));
        await("money goes back", () -> "REFUNDED".equals(gatewayStatus(refund)));
        pay(home, startPayment(home, during[0]));
        await("ticket is issued", () -> "TICKET_ISSUED".equals(status(homeDb, during[0])));
    }

    /** Một khoản đã thu ở cổng; test tự đặt REFUND_PENDING. */
    private UUID refundPending() {
        UUID id = Ids.uuidV7();
        homeDb.sql("INSERT INTO payment (id, kind, order_id, provider, amount, currency, status) SELECT ?, 'ORDER', id, 'mock', 1, 'VND', 'FAILED' FROM orders LIMIT 1").param(id).update();
        homeDb.sql("INSERT INTO mock_gateway_payment (txn_id, merchant_ref, amount, currency, status, expires_at) VALUES (?, ?, 1, 'VND', 'SUCCEEDED', now())")
                .params("t-" + id, id).update();
        return id;
    }

    private String gatewayStatus(UUID payment) {
        return homeDb.sql("SELECT status FROM mock_gateway_payment WHERE merchant_ref = ?").param(payment).query(String.class).single();
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @Order(2)
    void nothingLeavesBeforeTheCopyConfirms() throws Exception {
        UUID first = order(home);
        UUID second = order(home);
        var payment = startPayment(home, second);
        pay(home, startPayment(home, first));
        await("ticket to sell", () -> "TICKET_ISSUED".equals(status(homeDb, first)));
        UUID ticket = homeDb.sql("SELECT id FROM ticket WHERE order_id = ?").param(first).query(UUID.class).single();
        assertThat(call(home, HttpMethod.POST, "/api/tickets/" + ticket + "/resale", Map.of("price", 90_000)).getStatusCode().value()).isEqualTo(200);
        long zone = homeDb.sql("SELECT price_zone_id FROM ticket WHERE id = ?").param(ticket).query(Long.class).single();
        var bought = call(home, BUYER, HttpMethod.POST, "/api/performances/" + perf + "/resale/orders", Map.of("priceZoneId", zone, "maxPrice", 90_000));
        assertThat(bought.getStatusCode().value()).as("%s", bought.getBody()).isEqualTo(201);
        UUID resale = UUID.fromString((String) bought.getBody().get("orderId"));
        var resalePayment = call(home, BUYER, HttpMethod.POST, "/api/resale/orders/" + resale + "/payments", null);

        beforeSilenceIsNoticed(() -> {
            pay(home, payment);
            pay(home, resalePayment);
            assertThatThrownBy(() -> home.getBean(Standby.class).awaitCopied()).hasMessageContaining("Payments are paused");
            assertThat(status(homeDb, second)).as("chưa ai được thấy vé").isEqualTo("PAID");
            assertThat(ticketStatus(ticket)).as("vé chưa đổi chủ").isEqualTo("ISSUED");
        });
        await("ticket is issued", () -> "TICKET_ISSUED".equals(status(homeDb, second)));
        await("ticket changes hands", () -> "REISSUED".equals(ticketStatus(ticket)));

        withOtherRegionSilent(() -> {
            homeDb.sql("UPDATE performance SET starts_at = now() - interval '25 hours' WHERE id = (SELECT performance_id FROM resale_order WHERE id = ?)")
                    .param(resale).update();
            homeDb.sql("UPDATE resale_payout SET due_at = now() WHERE order_id = ?").param(resale).update();
            sleep(Duration.ofSeconds(1));
            assertThat(sentToSeller(resale)).isZero();
        });
        await("seller is paid", () -> sentToSeller(resale) == 1);
    }

    /** Hai cụm dùng chung tài khoản ở cổng: khoản của cụm khác không phải là khoản lạ. Và vùng chủ đang bị cô lập thì không được hoàn khoản nào. */
    @Test
    @Order(2)
    void statementChecksOnlyJudgeTheirOwnCell() {
        UUID lost = Ids.uuidV7();
        Ids.useCell(4);
        UUID ofAnotherCell = Ids.uuidV7();
        Ids.useCell(CELL);
        UUID ofNoCell = UUID.randomUUID();
        for (UUID id : List.of(lost, ofAnotherCell, ofNoCell)) {
            homeDb.sql("INSERT INTO mock_gateway_payment (txn_id, merchant_ref, amount, currency, status, expires_at) VALUES (?, ?, 1, 'VND', 'SUCCEEDED', now())")
                    .params("t-" + id, id).update();
        }
        var run = call(home, HttpMethod.POST, "/api/admin/statement-checks", Map.of("from", Instant.now().minusSeconds(60).toString(), "to",
                Instant.now().plusSeconds(60).toString()));
        assertThat(run.getStatusCode().value()).as("%s", run.getBody()).isEqualTo(200);
        assertThat((Integer) run.getBody().get("otherCells")).isGreaterThanOrEqualTo(2);
        assertThat(homeDb.sql("SELECT reference FROM payment_issue WHERE resolved_at IS NULL").query(UUID.class).list()).contains(lost)
                .doesNotContain(ofAnotherCell, ofNoCell);
        var refund = Map.of("references", List.of(lost));
        withOtherRegionSilent(() -> {
            problem(call(home, HttpMethod.POST, "/api/admin/payment-issues/refund", refund), 503, "other-region-unreachable");
            assertThat(gatewayStatus(lost)).isEqualTo("SUCCEEDED");
        });
        assertThat(call(home, HttpMethod.POST, "/api/admin/payment-issues/refund", refund).getBody()).containsEntry("refunded", List.of(lost.toString()));
        assertThat(gatewayStatus(lost)).isEqualTo("REFUNDED");
    }

    private String ticketStatus(UUID ticket) {
        return homeDb.sql("SELECT status FROM ticket WHERE id = ?").param(ticket).query(String.class).single();
    }

    private long sentToSeller(UUID resaleOrder) {
        return homeDb.sql("SELECT count(*) FROM mock_gateway_payout WHERE merchant_ref = ?").param(resaleOrder).query(Long.class).single();
    }

    /** Người vận hành cho chạy không cần bản sao: bán lại được ngay dù vùng kia còn chết. */
    @Test
    @Order(3)
    void operatorCanCarryOnWithoutTheOtherRegion() {
        withOtherRegionSilent(() -> {
            UUID id = order(home);
            problem(startPayment(home, id), 503, "other-region-unreachable");
            waitForCopies(false);
            await("payments resume", () -> home.getBean(Standby.class).isReachable());
            pay(home, startPayment(home, id));
            await("ticket is issued", () -> "TICKET_ISSUED".equals(status(homeDb, id)));
            waitForCopies(true);
            await("waiting again", () -> !home.getBean(Standby.class).isReachable());
        });
    }

    // ---------- tài khoản ở cụm khác ----------

    @Test
    @Order(3)
    void emailsOfAccountsFromAnotherCellComeFromItsLocalCopy() {
        var session = call(home, HttpMethod.POST, "/api/auth/register", Map.of("email", "buyer@example.com", "password", "long-enough"));
        long account = ((Number) session.getBody().get("userId")).longValue();
        assertThat(Ids.cellOf(account)).isEqualTo(CELL);
        await("account reaches the copy", () -> awayDb.sql("SELECT count(*) FROM user_account").query(Long.class).single() == 1);
        String copy = "http://localhost:" + away.getEnvironment().getProperty("local.server.port");
        assertThat(http.post().uri(copy + "/internal/region/account-emails").body(List.of(account)).retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(403);
        try (var other = new SpringApplicationBuilder(TicketingPlatformApplication.class).web(WebApplicationType.SERVLET).run("--server.port=0",
                "--spring.datasource.url=" + primaryDb.getJdbcUrl(), "--spring.datasource.username=test", "--spring.datasource.password=test",
                "--spring.flyway.enabled=false", "--ticketing.identity.trust-user-header=false",
                "--ticketing.region.peers.3=" + copy, "--ticketing.region.peers.4=http://localhost:1")) {
            var contacts = other.getBean(UserDirectory.class).emails(List.of(account, 3_000_000_999_998L, 4_000_000_000_001L));
            assertThat(contacts.emails()).isEqualTo(Map.of(account, "buyer@example.com"));
            assertThat(contacts.askLater()).containsExactly(4_000_000_000_001L);
        }
        Ids.useCell(CELL);
    }

    // ---------- chuyển vùng ----------

    @Test
    @Order(9)
    void theCopyTakesOverWithEverythingThatWasPaid() {
        UUID paid = order(home);
        pay(home, startPayment(home, paid));
        UUID opened = order(home);
        var payment = startPayment(home, opened); // khách đang ở trang thanh toán thì vùng chủ chết
        long lastPerf = perf;
        home.close();
        primaryDb.stop();

        awayDb.sql("ALTER SYSTEM SET synchronous_standby_names = ''").update();
        awayDb.sql("SELECT pg_promote()").query(Boolean.class).single();
        awayDb.sql("SELECT pg_reload_conf()").query(Boolean.class).single();
        await("the app noticed", () -> away.getBean(DatabaseRole.class).isPrimary() && away.getBean(Standby.class).isReachable());

        await("the paid order has its ticket", () -> "TICKET_ISSUED".equals(status(awayDb, paid)));
        pay(away, payment);
        await("the open payment completes here", () -> "TICKET_ISSUED".equals(status(awayDb, opened)));
        pay(away, startPayment(away, order(away)));
        long next = id(call(away, HttpMethod.POST, "/api/admin/events", Map.of("name", "After", "organizer", "Org")));
        assertThat(Ids.cellOf(next)).isEqualTo(CELL);
        assertThat(next).as("bỏ qua một đoạn, phòng khi vùng cũ đã phát ID mà bản sao chưa thấy").isGreaterThan(lastPerf + 900);
        await("invariants hold", () -> Boolean.TRUE.equals(call(away, HttpMethod.GET, "/api/admin/invariants/" + perf, null).getBody().get("ok")));
    }

    @Test
    @Order(1)
    void refusesToStartWithStockOutsidePostgres() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(TicketingPlatformApplication.class).web(WebApplicationType.SERVLET).run("--server.port=0",
                "--ticketing.region.cell=1", "--ticketing.inventory.ga-strategy=V3_REDIS_KAFKA", "--spring.flyway.enabled=false"))
                .hasStackTraceContaining("keeps the stock in Postgres");
    }
}
