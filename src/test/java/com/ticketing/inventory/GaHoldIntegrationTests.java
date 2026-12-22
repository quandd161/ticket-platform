package com.ticketing.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import com.ticketing.TestcontainersConfiguration;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ticketing.inventory.hold-ttl=1s", "ticketing.inventory.seats.availability-cache=0s",
        "ticketing.inventory.sweeper.interval=200ms" })
class GaHoldIntegrationTests {

    @LocalServerPort
    int port;

    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(s -> true, (req, res) -> { }) // không ném exception với 4xx/5xx
                .build();
    }

    @SuppressWarnings("unchecked")
    private long[] createGaPerformance(int capacity) {
        Map<String, Object> venue = http.post().uri("/api/admin/venues").body(Map.of(
                "name", "Test Arena", "city", "HCM",
                "sections", List.of(Map.of("code", "GA", "name", "Standing", "kind", "GA", "capacity", capacity))))
                .retrieve().body(Map.class);
        Map<String, Object> event = http.post().uri("/api/admin/events")
                .body(Map.of("name", "Test Concert", "organizer", "Org")).retrieve().body(Map.class);
        Map<String, Object> perf = http.post().uri("/api/admin/performances").body(Map.of(
                "eventId", event.get("id"), "venueId", venue.get("id"),
                "startsAt", Instant.now().plusSeconds(86_400).toString(),
                "priceZones", List.of(Map.of("code", "GA", "name", "GA", "price", 1_000_000,
                        "sectionCodes", List.of("GA")))))
                .retrieve().body(Map.class);
        var ga = (List<Map<String, Object>>) perf.get("gaInventories");
        http.post().uri("/api/admin/performances/{p}/sale-phases", perf.get("id")).body(Map.of(
                "startsAt", Instant.now().minusSeconds(60).toString(), "endsAt", Instant.now().plusSeconds(3_600).toString(),
                "perUserLimit", 10)).retrieve().toBodilessEntity();
        return new long[] { ((Number) perf.get("id")).longValue(), ((Number) ga.getFirst().get("gaInventoryId")).longValue() };
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> hold(long perf, long ga, long user, String key, int qty) {
        return http.post().uri("/api/performances/{p}/holds", perf)
                .header("X-User-Id", String.valueOf(user)).header("Idempotency-Key", key)
                .body(Map.of("gaInventoryId", ga, "quantity", qty))
                .retrieve().toEntity(Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invariants(long perf) {
        return http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class);
    }

    @SuppressWarnings("unchecked")
    private int available(long perf) {
        Map<String, Object> body = http.get().uri("/api/performances/{p}/availability", perf).retrieve().body(Map.class);
        return ((Number) ((List<Map<String, Object>>) body.get("ga")).getFirst().get("available")).intValue();
    }

    @Test
    void holdIsIdempotentAndReleaseReturnsStock() {
        long[] ids = createGaPerformance(5);
        String key = UUID.randomUUID().toString();

        var first = hold(ids[0], ids[1], 1, key, 2);
        assertThat(first.getStatusCode().value()).isEqualTo(201);
        var replay = hold(ids[0], ids[1], 1, key, 2);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("holdId")).isEqualTo(first.getBody().get("holdId"));
        assertThat(available(ids[0])).isEqualTo(3);

        var holdId = first.getBody().get("holdId");
        assertThat(http.delete().uri("/api/holds/{h}", holdId).header("X-User-Id", "1")
                .retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(204);
        // huỷ lần hai: idempotent, không trả kho hai lần
        http.delete().uri("/api/holds/{h}", holdId).header("X-User-Id", "1").retrieve().toBodilessEntity();
        assertThat(available(ids[0])).isEqualTo(5);
        assertThat(invariants(ids[0]).get("ok")).isEqualTo(true);
    }

    @Test
    void rejectsWhenSoldOut() {
        long[] ids = createGaPerformance(1);
        assertThat(hold(ids[0], ids[1], 1, "k1", 1).getStatusCode().value()).isEqualTo(201);
        var rejected = hold(ids[0], ids[1], 2, "k2", 1);
        assertThat(rejected.getStatusCode().value()).isEqualTo(409);
        assertThat(rejected.getBody().get("title")).isEqualTo("sold-out");
    }

    @Test
    void sweeperReturnsStockOfExpiredHolds() throws InterruptedException {
        long[] ids = createGaPerformance(3);
        hold(ids[0], ids[1], 1, "a", 2);
        assertThat(available(ids[0])).isEqualTo(1);

        long deadline = System.currentTimeMillis() + 10_000;
        while (available(ids[0]) != 3 && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertThat(available(ids[0])).isEqualTo(3);
        assertThat(invariants(ids[0]).get("ok")).isEqualTo(true);
    }
}
