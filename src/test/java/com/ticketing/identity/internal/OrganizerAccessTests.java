package com.ticketing.identity.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.ticketing.TestcontainersConfiguration;
import com.ticketing.identity.ForOrganizers;

/** Hai ban tổ chức dùng chung một hệ thống: mỗi ban chỉ đụng được vào sự kiện của mình (ADR-0031). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = { "ticketing.identity.trust-user-header=false",
        "ticketing.identity.admin-email=org-boss@example.com", "ticketing.identity.ended-sessions-refresh=1h" })
@SuppressWarnings({ "unchecked", "rawtypes" })
class OrganizerAccessTests {

    /** Một sự kiện đủ thứ để đụng vào. */
    private record Show(long organizer, long event, long performance, long zone, UUID ticket) {
    }

    @LocalServerPort
    int port;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    Tokens tokens;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    private RestClient http;
    private final String admin = "ADMIN";
    private long ours;
    private long theirs;
    private String us;
    private String them;
    private long venue;
    private Show mine;
    private Show others;

    @BeforeEach
    void twoOrganizers() {
        http = RestClient.builder().baseUrl("http://localhost:" + port).defaultStatusHandler(s -> true, (req, res) -> { }).build();
        ours = organizer("Ours " + System.nanoTime());
        theirs = organizer("Theirs " + System.nanoTime());
        us = token("ORGANIZER", ours);
        them = token("ORGANIZER", theirs);
        venue = id(ok(call(HttpMethod.POST, "/api/admin/venues", us, Map.of("name", "Hall", "city", "HN", "sections",
                List.of(Map.of("code", "GA", "name", "Standing", "kind", "GA", "capacity", 10))))));
        mine = show(us, ours);
        others = show(them, theirs);
    }

    private String token(String role, Long organizer) {
        return tokens.issue(new Tokens.Identity(70, role, true, 0, organizer, true)).accessToken();
    }

    private ResponseEntity<Map> call(HttpMethod method, String path, String as, Object body) {
        var req = http.method(method).uri(URI.create("http://localhost:" + port + path)).header("Authorization", "Bearer " + (as.equals(admin) ? token("ADMIN", null) : as));
        return (body == null ? req : req.body(body)).retrieve().toEntity(Map.class);
    }

    private static Map ok(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().is2xxSuccessful()).as("%s %s", res.getStatusCode(), res.getBody()).isTrue();
        return res.getBody();
    }

    private static void refused(ResponseEntity<Map> res, int status, String type) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(status);
        assertThat(res.getBody()).containsEntry("title", type);
    }

    private static long id(Map body) {
        return ((Number) body.get("id")).longValue();
    }

    private long organizer(String name) {
        return id(ok(call(HttpMethod.POST, "/api/admin/organizers", admin, Map.of("name", name))));
    }

    private Map<String, Object> performance(long event) {
        return Map.of("eventId", event, "venueId", venue, "startsAt", Instant.now().plusSeconds(864_000).toString(), "priceZones",
                List.of(Map.of("code", "Z", "name", "Standing", "price", 1000, "sectionCodes", List.of("GA"))));
    }

    private Show show(String as, long organizer) {
        long event = id(ok(call(HttpMethod.POST, "/api/admin/events", as, Map.of("name", "Night", "organizer", "Someone famous"))));
        Map p = ok(call(HttpMethod.POST, "/api/admin/performances", as, performance(event)));
        long zone = id(((List<Map>) p.get("priceZones")).getFirst());
        UUID order = UUID.randomUUID();
        UUID ticket = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO orders (id, user_id, performance_id, hold_id, status, total_amount, idempotency_key, expires_at)
                VALUES (?, 8, ?, ?, 'TICKET_ISSUED', 1, ?, now())""").params(order, id(p), UUID.randomUUID(), order.toString()).update();
        long item = jdbc.sql("INSERT INTO order_item (order_id, price_zone_id, quantity, unit_price) VALUES (?, ?, 1, 1) RETURNING id").params(order, zone)
                .query(Long.class).single();
        jdbc.sql("""
                INSERT INTO ticket (id, order_id, order_item_id, serial, user_id, performance_id, price_zone_id, qr, status)
                VALUES (?, ?, ?, 1, 8, ?, ?, 'x', 'ISSUED')""").params(ticket, order, item, id(p), zone).update();
        return new Show(organizer, event, id(p), zone, ticket);
    }

    private record Api(HttpMethod method, String path, boolean forOrganizers) {

        boolean namesItsTarget() {
            return OwnedIds.PATH_VARIABLES.keySet().stream().anyMatch(v -> path.contains("{" + v + "}"));
        }

        String on(Show show) {
            return path.replace("{organizerId}", "" + show.organizer()).replace("{eventId}", "" + show.event()).replace("{performanceId}", "" + show.performance()).replace("{priceZoneId}", "" + show.zone())
                    .replace("{ticketId}", show.ticket().toString()).replaceAll("\\{(orderId)}", UUID.randomUUID().toString()).replaceAll("\\{\\w+}", "1");
        }
    }

    private List<Api> managementApis() {
        List<Api> found = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, method) -> info.getPatternValues().stream().filter(p -> p.startsWith("/api/admin/"))
                .forEach(p -> info.getMethodsCondition().getMethods().forEach(m -> found.add(new Api(m.asHttpMethod(), p, method.hasMethodAnnotation(ForOrganizers.class))))));
        assertThat(found).hasSizeGreaterThan(30);
        return found;
    }

    /** API mới nào quên nghĩ tới quyền thì rơi vào một trong hai nhóm này và bị từ chối. */
    @Test
    void everyManagementApiRefusesSomeoneElsesEvent() {
        String nobody = token("USER", null);
        String scanner = token("GATE", ours);
        for (Api api : managementApis()) {
            String path = api.on(others);
            Object body = api.method() == HttpMethod.GET || api.method() == HttpMethod.DELETE ? null : Map.of();
            for (String who : List.of(nobody, scanner)) {
                refused(call(api.method(), path, who, body), 403, "admin-only");
            }
            if (!api.forOrganizers()) {
                refused(call(api.method(), path, us, body), 403, "admin-only");
            } else if (api.namesItsTarget()) {
                refused(call(api.method(), path, us, body), 403, "not-your-event");
            }
        }
    }

    /** Danh sách này phải đổi thì hãy đọc ADR-0031 trước: những việc chỉ admin làm được là tiền của nền tảng và quyền của người khác. */
    @Test
    void whatOnlyAnAdminCanDo() {
        assertThat(managementApis().stream().filter(a -> !a.forOrganizers()).map(a -> a.method() + " " + a.path()).sorted().toList())
                .containsExactly("DELETE /api/admin/users/{userId}/lock", "DELETE /api/admin/users/{userId}/two-factor", "GET /api/admin/organizers", "GET /api/admin/payment-issues", "GET /api/admin/statement-checks",
                        "GET /api/admin/users", "GET /api/admin/users/{userId}", "POST /api/admin/organizers", "POST /api/admin/payment-issues/refund",
                        "POST /api/admin/resale/payouts/{orderId}/approve", "POST /api/admin/statement-checks", "PUT /api/admin/events/{eventId}/organizer",
                        "PUT /api/admin/users/{userId}/lock", "PUT /api/admin/users/{userId}/role");
        // Có dấu mà id không nằm trên đường dẫn: controller phải tự hỏi. Từng API ở đây có test riêng bên dưới.
        assertThat(managementApis().stream().filter(a -> a.forOrganizers() && !a.namesItsTarget()).map(a -> a.method() + " " + a.path()).sorted().toList())
                .containsExactly("GET /api/admin/events", "GET /api/admin/venues", "GET /api/admin/vouchers/{code}", "POST /api/admin/events", "POST /api/admin/performances",
                        "POST /api/admin/tickets/{ticketId}/revoke", "POST /api/admin/venues", "POST /api/admin/vouchers");
    }

    @Test
    void anOrganizerRunsTheirOwnEvent() {
        String perf = "/api/admin/performances/" + mine.performance();
        Instant opens = Instant.now().plusSeconds(3_600);
        long phase = id(ok(call(HttpMethod.POST, perf + "/sale-phases", us,
                Map.of("startsAt", opens.toString(), "endsAt", opens.plusSeconds(60).toString(), "perUserLimit", 2))));
        // Suất của mình, đợt bán của người khác
        long foreign = id(ok(call(HttpMethod.POST, "/api/admin/performances/" + others.performance() + "/sale-phases", them,
                Map.of("startsAt", opens.toString(), "endsAt", opens.plusSeconds(60).toString(), "perUserLimit", 2))));
        refused(call(HttpMethod.DELETE, perf + "/sale-phases/" + foreign, us, null), 404, "not-found");
        ok(call(HttpMethod.DELETE, perf + "/sale-phases/" + phase, us, null));
        ok(call(HttpMethod.PUT, "/api/admin/price-zones/" + mine.zone() + "/price", us, Map.of("price", 2000)));
        ok(call(HttpMethod.PUT, perf + "/waiting-room", us, Map.of("opensAt", opens.toString(), "admitPerSecond", 1, "maxActive", 1, "passTtlSeconds", 60)));
        ok(call(HttpMethod.GET, perf + "/gate-report", us, null));
        ok(call(HttpMethod.GET, "/api/admin/invariants/" + mine.performance(), us, null));
        ok(call(HttpMethod.POST, perf + "/cancel", us, Map.of("reason", "rain")));
        ok(call(HttpMethod.GET, "/api/admin/performances/" + others.performance() + "/changes", admin, null));
    }

    /** Spring đọc được nhiều cách viết của một con số. Cách nào người kiểm tra không đọc được thì phải từ chối. */
    @Test
    void theCheckCannotBeFooledByTheShapeOfTheId() {
        String hex = "0x" + Long.toHexString(others.performance());
        for (String id : List.of(hex, hex.replace("0x", "%23"), "%20" + others.performance(), others.performance() + "%20", "+" + others.performance(), "0" + others.performance(),
                "-1", "999999999999999999999")) {
            assertThat(call(HttpMethod.GET, "/api/admin/performances/" + id + "/gate-report", us, null).getStatusCode().value()).as(id).isBetween(400, 499);
        }
        refused(call(HttpMethod.GET, "/api/admin/performances/" + others.performance() + "/gate-report?performanceId=" + mine.performance(), us, null), 403, "not-your-event");
        refused(call(HttpMethod.GET, "/api/admin/performances/987654321/gate-report", us, null), 403, "not-your-event");
    }

    @Test
    void eventsAndPerformancesStayWithTheirOrganizer() {
        Map event = http.get().uri("/api/events/{e}", mine.event()).retrieve().body(Map.class);
        assertThat((String) event.get("organizer")).startsWith("Ours"); // không tự gõ tên ban khác được
        assertThat(((Number) event.get("organizerId")).longValue()).isEqualTo(ours);
        long sneaky = id(ok(call(HttpMethod.POST, "/api/admin/events", us, Map.of("name", "Fake", "organizer", "x", "organizerId", theirs))));
        assertThat(listed(us)).containsExactly(sneaky, mine.event());
        assertThat(listed(them)).containsExactly(others.event());
        assertThat(listed(admin)).contains(sneaky, mine.event(), others.event());
        refused(call(HttpMethod.POST, "/api/admin/performances", us, performance(others.event())), 403, "not-your-event");
        refused(call(HttpMethod.POST, "/api/admin/performances", us, performance(987_654_321)), 403, "not-your-event");
    }

    private List<Long> listed(String as) {
        return ((List<Map>) ok(call(HttpMethod.GET, "/api/admin/events?limit=100", as, null)).get("items")).stream().map(OrganizerAccessTests::id).toList();
    }

    @Test
    void anUnassignedEventBelongsToAdminsUntilTheyGiveItAway() {
        long event = id(ok(call(HttpMethod.POST, "/api/admin/events", admin, Map.of("name", "Old", "organizer", "Typed name"))));
        refused(call(HttpMethod.POST, "/api/admin/performances", us, performance(event)), 403, "not-your-event");
        String owner = "/api/admin/events/" + event + "/organizer";
        assertThat((String) ok(call(HttpMethod.PUT, owner, admin, Map.of("organizerId", ours))).get("organizer")).startsWith("Ours");
        ok(call(HttpMethod.POST, "/api/admin/performances", us, performance(event)));
        ok(call(HttpMethod.PUT, owner, admin, Map.of("organizerId", theirs)));
        refused(call(HttpMethod.POST, "/api/admin/performances", us, performance(event)), 403, "not-your-event"); // cùng token, mất quyền ngay
        assertThat((String) ok(call(HttpMethod.PUT, owner, admin, Map.of())).get("organizer")).startsWith("Theirs"); // tên người mua đọc không biến mất
        refused(call(HttpMethod.PUT, owner, admin, Map.of("organizerId", 987_654_321)), 404, "not-found");
        refused(call(HttpMethod.PUT, "/api/admin/events/987654321/organizer", admin, Map.of("organizerId", ours)), 404, "not-found");
        refused(call(HttpMethod.POST, "/api/admin/events", admin, Map.of("name", "x", "organizerId", 987_654_321)), 404, "not-found");
    }

    @Test
    void vouchersOnlyTouchTheirOwnRevenue() {
        String code = "V" + System.nanoTime();
        var voucher = new HashMap<String, Object>(Map.of("code", code, "percentOff", 10, "startsAt", Instant.now().toString(),
                "endsAt", Instant.now().plusSeconds(3_600).toString(), "total", 5));
        refused(call(HttpMethod.POST, "/api/admin/vouchers", us, voucher), 400, "invalid-request");
        voucher.put("performanceId", others.performance());
        refused(call(HttpMethod.POST, "/api/admin/vouchers", us, voucher), 403, "not-your-event");
        voucher.put("performanceId", mine.performance());
        ok(call(HttpMethod.POST, "/api/admin/vouchers", us, voucher));
        ok(call(HttpMethod.GET, "/api/admin/vouchers/" + code, us, null));
        refused(call(HttpMethod.GET, "/api/admin/vouchers/" + code, them, null), 403, "not-your-event");
        voucher.remove("performanceId");
        voucher.put("code", code + "-ALL");
        ok(call(HttpMethod.POST, "/api/admin/vouchers", admin, voucher));
        refused(call(HttpMethod.GET, "/api/admin/vouchers/" + code + "-ALL", us, null), 403, "not-your-event");
    }

    @Test
    void ticketsAndGates() {
        refused(call(HttpMethod.POST, "/api/admin/tickets/" + others.ticket() + "/revoke", us, null), 403, "not-your-event");
        refused(call(HttpMethod.POST, "/api/admin/tickets/" + UUID.randomUUID() + "/revoke", us, null), 403, "not-your-event");
        assertThat(jdbc.sql("SELECT status FROM ticket WHERE id = ?").param(others.ticket()).query(String.class).single()).isEqualTo("ISSUED");
        ok(call(HttpMethod.POST, "/api/admin/tickets/" + mine.ticket() + "/revoke", us, null));

        String scanner = token("GATE", ours);
        String anyGate = token("GATE", null);
        for (String who : List.of(scanner, us)) {
            ok(call(HttpMethod.GET, "/api/gate/performances/" + mine.performance() + "/bundle", who, null));
            refused(call(HttpMethod.GET, "/api/gate/performances/" + others.performance() + "/bundle", who, null), 403, "not-your-event");
            ok(call(HttpMethod.POST, "/api/gate/check-ins", who, scans(mine)));
            refused(call(HttpMethod.POST, "/api/gate/check-ins", who, scans(others)), 403, "not-your-event");
        }
        ok(call(HttpMethod.POST, "/api/gate/check-ins", anyGate, scans(others))); // máy quét từ trước khi có ban tổ chức
        refused(call(HttpMethod.POST, "/api/gate/check-ins", token("USER", null), scans(mine)), 403, "gate-only");
    }

    /** Người soát vé chọn suất ở danh sách này: của ban mình, quanh hôm nay, suất gần nhất trước. */
    @Test
    void aScannerSeesOnlyTheShowsItCanScan() {
        long later = id(ok(call(HttpMethod.POST, "/api/admin/performances", us, performance(mine.event()))));
        long lastNight = id(ok(call(HttpMethod.POST, "/api/admin/performances", us, performance(mine.event()))));
        long longGone = id(ok(call(HttpMethod.POST, "/api/admin/performances", us, performance(mine.event()))));
        long farAway = id(ok(call(HttpMethod.POST, "/api/admin/performances", us, performance(mine.event()))));
        Map.of(later, "11 days", lastNight, "-20 hours", longGone, "-2 days", farAway, "40 days").forEach((id, in) ->
                jdbc.sql("UPDATE performance SET starts_at = now() + ?::interval WHERE id = ?").params(in, id).update());
        for (String who : List.of(token("GATE", ours), us)) {
            assertThat(atTheGate(who)).containsExactly(lastNight, mine.performance(), later);
        }
        assertThat(atTheGate(token("GATE", theirs))).containsExactly(others.performance());
        assertThat(atTheGate(token("GATE", null))).contains(mine.performance(), others.performance());
        refused(call(HttpMethod.GET, "/api/gate/performances", token("USER", null), null), 403, "gate-only");
        refused(call(HttpMethod.GET, "/api/gate/performances", token("ORGANIZER", null), null), 403, "gate-only");
    }

    private List<Long> atTheGate(String who) {
        return ((List<Map>) ok(call(HttpMethod.GET, "/api/gate/performances", who, null)).get("performances")).stream().map(OrganizerAccessTests::id).toList();
    }

    private static Map<String, Object> scans(Show show) {
        return Map.of("performanceId", show.performance(), "device", "g1", "scans", List.of(Map.of("scanId", UUID.randomUUID(), "qr", "nonsense", "admitted", false)));
    }

    /** Token hỏng một nửa: có quyền mà không biết của ban nào thì không được coi là admin. */
    @Test
    void anOrganizerWithoutAnOrganizerCanDoNothing() {
        String lost = token("ORGANIZER", null);
        refused(call(HttpMethod.GET, "/api/admin/events", lost, null), 403, "admin-only");
        refused(call(HttpMethod.GET, "/api/admin/performances/" + mine.performance() + "/gate-report", lost, null), 403, "admin-only");
        refused(call(HttpMethod.GET, "/api/gate/performances/" + mine.performance() + "/bundle", lost, null), 403, "gate-only");
    }

    @Test
    void anAdminHiresAndFires() {
        String email = "o" + System.nanoTime() + "@example.com";
        var credentials = Map.of("email", email, "password", "correct horse");
        Map account = http.post().uri("/api/auth/register").body(credentials).retrieve().body(Map.class);
        String role = "/api/admin/users/" + account.get("userId") + "/role";
        refused(call(HttpMethod.PUT, role, admin, Map.of("role", "ORGANIZER")), 400, "invalid-request");
        refused(call(HttpMethod.PUT, role, admin, Map.of("role", "ADMIN", "organizerId", ours)), 400, "invalid-request");
        refused(call(HttpMethod.PUT, role, admin, Map.of("role", "ORGANIZER", "organizerId", 987_654_321)), 404, "not-found");
        assertThat(ok(call(HttpMethod.PUT, role, admin, Map.of("role", "ORGANIZER", "organizerId", ours)))).containsEntry("organizerId", (int) ours);

        Map session = http.post().uri("/api/auth/login").body(credentials).retrieve().body(Map.class);
        assertThat(session).containsEntry("role", "ORGANIZER");
        assertThat((String) session.get("organizer")).startsWith("Ours");
        String worker = (String) session.get("accessToken");
        assertThat(listed(worker)).containsExactly(mine.event());
        var ourPeople = ((List<Map>) ok(call(HttpMethod.GET, "/api/admin/organizers", admin, null)).get("organizers")).stream().filter(o -> id(o) == ours).findFirst().orElseThrow();
        assertThat((List<Map>) ourPeople.get("members")).singleElement().satisfies(m -> assertThat(m).containsEntry("email", email).containsEntry("role", "ORGANIZER"));

        ok(call(HttpMethod.PUT, role, admin, Map.of("role", "USER")));
        refused(call(HttpMethod.GET, "/api/admin/events", worker, null), 401, "unauthenticated");
        assertThat(jdbc.sql("SELECT organizer_id IS NULL FROM user_account WHERE email = ?").param(email).query(Boolean.class).single()).isTrue();

        // Chủ của ADMIN_EMAIL từng bị hạ xuống ban tổ chức: đăng nhập lại vẫn thành admin được
        jdbc.sql("DELETE FROM user_account WHERE email = 'org-boss@example.com'").update();
        jdbc.sql("UPDATE user_account SET email = 'org-boss@example.com', email_verified_at = now(), role = 'ORGANIZER', organizer_id = ? WHERE email = ?").params(ours, email).update();
        assertThat(http.post().uri("/api/auth/login").body(Map.of("email", "org-boss@example.com", "password", "correct horse")).retrieve().body(Map.class))
                .containsEntry("role", "ADMIN").doesNotContainKey("organizer");
    }

    @Test
    void namesAreUnique() {
        String name = "Unique " + System.nanoTime();
        organizer(name);
        refused(call(HttpMethod.POST, "/api/admin/organizers", admin, Map.of("name", " " + name.toUpperCase() + " ")), 409, "organizer-exists");
        refused(call(HttpMethod.POST, "/api/admin/organizers", admin, Map.of("name", " ")), 400, "invalid-request");
    }
}
