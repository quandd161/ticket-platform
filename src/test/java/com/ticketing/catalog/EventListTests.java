package com.ticketing.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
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

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@SuppressWarnings({ "unchecked", "rawtypes" })
class EventListTests {

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    RestClient http;

    @BeforeEach
    void setUp() {
        http = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (q, r) -> { }).build();
    }

    private long event(String name, String status) {
        return jdbc.sql("INSERT INTO event (name, organizer, status) VALUES (?, 'Org', ?) RETURNING id")
                .params(name, status).query(Long.class).single();
    }

    private void performance(long eventId, String startsIn, String status) {
        jdbc.sql("""
                WITH v AS (INSERT INTO venue (name, city) VALUES ('V', 'HCM') RETURNING id)
                INSERT INTO performance (event_id, venue_id, starts_at, status) SELECT ?, id, now() + ?::interval, ? FROM v""")
                .params(eventId, startsIn, status).update();
    }

    private ResponseEntity<Map> list(String query) {
        return http.get().uri("/api/events" + query).retrieve().toEntity(Map.class);
    }

    @Test
    void pagesThroughPublishedEventsNewestFirstWithoutGapsOrRepeats() {
        List<Long> created = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            created.addFirst(event("Paged " + i, "PUBLISHED"));
            event("Hidden " + i, "DRAFT");
        }
        List<Long> seen = new ArrayList<>();
        Object cursor = null;
        do {
            Map page = list("?limit=2" + (cursor == null ? "" : "&after=" + cursor)).getBody();
            assertThat((List<Map>) page.get("items")).hasSizeLessThanOrEqualTo(2)
                    .allSatisfy(e -> assertThat(e.get("status")).isEqualTo("PUBLISHED"));
            ((List<Map>) page.get("items")).forEach(e -> seen.add(((Number) e.get("id")).longValue()));
            event("Arrives while paging", "PUBLISHED"); // không được làm lặp dòng ở trang sau
            cursor = page.get("nextCursor");
        } while (cursor != null);
        assertThat(seen).doesNotHaveDuplicates().containsSubsequence(created);
    }

    @Test
    void showsTheNearestUpcomingPerformance() {
        long id = event("Tour", "PUBLISHED");
        performance(id, "-1 day", "ENDED");
        performance(id, "1 day", "CANCELLED");
        performance(id, "3 days", "ON_SALE");
        performance(id, "9 days", "ON_SALE");
        long none = event("No dates yet", "PUBLISHED");
        var items = (List<Map>) list("?limit=100").getBody().get("items");
        String next = (String) items.stream().filter(e -> ((Number) e.get("id")).longValue() == id).findFirst().orElseThrow()
                .get("nextPerformanceAt");
        assertThat(java.time.Instant.parse(next)).isBetween(java.time.Instant.now().plusSeconds(2 * 86_400),
                java.time.Instant.now().plusSeconds(4 * 86_400));
        assertThat(items.stream().filter(e -> ((Number) e.get("id")).longValue() == none).findFirst().orElseThrow()
                .get("nextPerformanceAt")).isNull();
    }

    private ResponseEntity<Map> create(String path, Map<String, ?> body) {
        return http.post().uri("/api/admin" + path).body(body).retrieve().toEntity(Map.class);
    }

    private static Map<String, Object> seated(String code, int rows, int seats) {
        return Map.of("code", code, "name", "Hall " + code, "kind", "SEATED", "rows", rows, "seatsPerRow", seats);
    }

    @Test
    void theOrganizerSeesTheVenuesWithTheirSections() {
        var ga = Map.of("code", "GA", "name", "Floor", "kind", "GA", "capacity", 50);
        Object id = create("/venues", Map.of("name", "Opera", "city", "HN", "sections", List.of(seated("A", 2, 3), ga))).getBody().get("id");
        var venue = ((List<Map>) http.get().uri("/api/admin/venues").retrieve().body(Map.class).get("venues")).getFirst();
        assertThat(venue).containsEntry("id", id).containsEntry("name", "Opera");
        assertThat((List<Map>) venue.get("sections")).extracting(s -> s.get("code") + " " + s.get("capacity")).containsExactly("A 6", "GA 50");
    }

    /** Thiếu trường nào thì người nhập phải biết, không phải nhận 500. */
    @Test
    void whatTheOrganizerForgotIsNamed() {
        var venue = Map.of("name", "Opera", "city", "HN", "sections", List.of(seated("A", 2, 3)));
        long venueId = ((Number) create("/venues", venue).getBody().get("id")).longValue();
        long eventId = event("Gala", "PUBLISHED");
        String at = java.time.Instant.now().plusSeconds(86_400).toString();
        var zone = Map.of("code", "Z", "name", "All", "price", 1, "sectionCodes", List.of("A"));
        Map.<String, List<Map<String, ?>>>of(
                "/venues", List.of(Map.of("name", "Opera", "sections", List.of(seated("A", 2, 3))), Map.of("name", " ", "city", "HN", "sections", List.of(seated("A", 2, 3))),
                        Map.of("name", "Opera", "city", "HN", "sections", List.of(seated("A", 2, 3), seated("A", 1, 1))),
                        Map.of("name", "Opera", "city", "HN", "sections", List.of(seated("A", 100_000, 100_000)))),
                "/events", List.of(Map.of("name", "Gala"), Map.of("organizer", "Org")),
                "/performances", List.of(Map.of("eventId", eventId, "venueId", venueId, "priceZones", List.of(zone)), Map.of("eventId", eventId, "venueId", venueId, "startsAt", at),
                        Map.of("eventId", eventId, "venueId", venueId, "startsAt", at, "priceZones", List.of(Map.of("code", "Z", "name", "All", "price", 1)))))
                .forEach((path, bodies) -> bodies.forEach(b -> assertThat(create(path, b).getBody()).as("%s %s", path, b).containsEntry("title", "invalid-request")));
    }

    @Test
    void rejectsBadParameters() {
        assertThat(list("?limit=0").getStatusCode().value()).isEqualTo(400);
        assertThat(list("?limit=101").getStatusCode().value()).isEqualTo(400);
        assertThat(list("?status=DRAFT").getStatusCode().value()).isEqualTo(400);
        assertThat(((List<?>) list("?status=CANCELLED").getBody().get("items"))).isEmpty();
    }
}
