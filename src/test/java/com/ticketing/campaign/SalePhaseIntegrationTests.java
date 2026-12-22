package com.ticketing.campaign;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import com.ticketing.TestcontainersConfiguration;

/** Đợt bán và giới hạn mỗi user nhìn từ API. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ticketing.inventory.hold-ttl=1h", "ticketing.inventory.sweeper.interval=200ms" })
@SuppressWarnings({ "unchecked", "rawtypes" })
class SalePhaseIntegrationTests {

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;

    RestClient http;
    long perf;
    long ga;

    @BeforeEach
    void createPerformance() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(s -> true, (req, res) -> { })
                .build();
        var venue = post("/api/admin/venues", Map.of("name", "Arena", "city", "HCM", "sections",
                List.of(Map.of("code", "GA", "name", "Standing", "kind", "GA", "capacity", 100)))).getBody();
        var event = post("/api/admin/events", Map.of("name", "Concert", "organizer", "Org")).getBody();
        var view = post("/api/admin/performances", Map.of("eventId", event.get("id"), "venueId", venue.get("id"),
                "startsAt", Instant.now().plusSeconds(86_400).toString(), "priceZones",
                List.of(Map.of("code", "GA", "name", "GA", "price", 1_000, "sectionCodes", List.of("GA"))))).getBody();
        perf = ((Number) view.get("id")).longValue();
        ga = ((Number) ((List<Map>) view.get("gaInventories")).getFirst().get("gaInventoryId")).longValue();
    }

    private ResponseEntity<Map> post(String path, Object body) {
        return http.post().uri(path).body(body).retrieve().toEntity(Map.class);
    }

    private ResponseEntity<Map> phase(long performanceId, long fromSeconds, long toSeconds, int limit) {
        Instant now = Instant.now();
        return post("/api/admin/performances/" + performanceId + "/sale-phases",
                Map.of("startsAt", now.plusSeconds(fromSeconds).toString(), "endsAt", now.plusSeconds(toSeconds).toString(),
                        "perUserLimit", limit));
    }

    private ResponseEntity<Map> hold(long user, String key, int qty) {
        return http.post().uri("/api/performances/{p}/holds", perf)
                .header("X-User-Id", String.valueOf(user)).header("Idempotency-Key", key)
                .body(Map.of("gaInventoryId", ga, "quantity", qty))
                .retrieve().toEntity(Map.class);
    }

    private static void assertProblem(ResponseEntity<Map> response, int status, String type) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody().get("title")).isEqualTo(type);
    }

    private Map invariants() {
        return http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class);
    }

    @Test
    void holdsAreRejectedOutsideTheSaleWindow() {
        assertProblem(hold(1, "closed-none", 1), 403, "sale-not-open");
        phase(perf, -20, -10, 4);
        assertProblem(hold(1, "closed-ended", 1), 403, "sale-not-open");
        phase(perf, 3600, 7200, 4);
        var early = hold(1, "closed-early", 1);
        assertProblem(early, 403, "sale-not-open");
        assertThat((String) early.getBody().get("detail")).startsWith("Sale opens at");
    }

    @Test
    void limitCountsAllActiveHoldsOfAUserAndReleaseGivesItBack() {
        assertThat(phase(perf, -10, 3600, 4).getStatusCode().value()).isEqualTo(201);
        assertProblem(hold(1, "lim-big", 5), 422, "limit-exceeded");
        var first = hold(1, "lim-a", 3);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        assertProblem(hold(1, "lim-b", 2), 422, "limit-exceeded");
        assertThat(hold(1, "lim-a", 3).getStatusCode().value()).isEqualTo(200); // replay không tính thêm
        assertThat(hold(2, "lim-c", 4).getStatusCode().value()).isEqualTo(201); // user khác không bị ảnh hưởng

        for (int i = 0; i < 2; i++) { // huỷ hai lần chỉ trả quota một lần
            http.delete().uri("/api/holds/{h}", first.getBody().get("holdId")).header("X-User-Id", "1")
                    .retrieve().toBodilessEntity();
        }
        assertThat(hold(1, "lim-d", 4).getStatusCode().value()).isEqualTo(201);
        assertProblem(hold(1, "lim-e", 1), 422, "limit-exceeded");
        assertThat(invariants().get("ok")).isEqualTo(true);
    }

    @Test
    void expiredHoldGivesQuotaBack() throws InterruptedException {
        phase(perf, -10, 3600, 2);
        assertThat(hold(1, "exp-a", 2).getStatusCode().value()).isEqualTo(201);
        jdbc.sql("UPDATE hold SET expires_at = now() - interval '1 second' WHERE performance_id = ?").param(perf).update();
        long deadline = System.currentTimeMillis() + 10_000;
        int status;
        do {
            Thread.sleep(100);
            status = hold(1, "exp-b", 2).getStatusCode().value();
        } while (status != 201 && System.currentTimeMillis() < deadline);
        assertThat(status).isEqualTo(201);
        assertThat(invariants().get("ok")).isEqualTo(true);
    }

    @Test
    void replayStillWorksAfterTheSaleCloses() throws InterruptedException {
        phase(perf, -10, 2, 2);
        var first = hold(1, "late-a", 1);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        Thread.sleep(2_100);
        assertProblem(hold(1, "late-b", 1), 403, "sale-not-open");
        var replay = hold(1, "late-a", 1);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("holdId")).isEqualTo(first.getBody().get("holdId"));
    }

    @Test
    void adminApiValidatesPhasesAndPerformanceShowsThem() {
        assertThat(phase(perf, 0, 100, 4).getStatusCode().value()).isEqualTo(201);
        assertProblem(phase(perf, 50, 200, 4), 409, "sale-phase-overlap");
        assertProblem(phase(perf, 300, 200, 4), 400, "invalid-request");
        assertProblem(phase(perf, 300, 400, 0), 400, "invalid-request");
        assertProblem(phase(999_999_999, 0, 100, 4), 404, "not-found");
        Map view = http.get().uri("/api/performances/{p}", perf).retrieve().body(Map.class);
        assertThat((List<Map>) view.get("salePhases")).singleElement()
                .satisfies(p -> assertThat(p.get("perUserLimit")).isEqualTo(4));
    }
}
