package com.ticketing.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import com.ticketing.SaleFlowTest;

import io.micrometer.core.instrument.MeterRegistry;

@TestPropertySource(properties = { "ticketing.in-flight.crowd=2", "ticketing.in-flight.members=2", "ticketing.rate-limit.enabled=false" })
@SuppressWarnings("rawtypes")
class InFlightLimitTests extends SaleFlowTest {

    @Autowired
    DataSource db;
    @Autowired
    MeterRegistry meters;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    private ResponseEntity<Map> tryHold(long user) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/holds", user, UUID.randomUUID().toString(), Map.of("gaInventoryId", ga, "quantity", 1));
    }

    private void awaitInFlight(String lane, int n) {
        await(lane + " in flight = " + n, () -> meters.get("ticketing.in-flight").tag("lane", lane).gauge().value() == n);
    }

    /** Dòng kho bị khoá nên hai lượt giữ vé đứng chờ và chiếm hết chỗ của đám đông. */
    @Test
    void aFullCrowdIsRefusedAtOnceWhileTicketHoldersGoThrough() throws Exception {
        UUID mine = hold(USER, 1);
        List<CompletableFuture<ResponseEntity<Map>>> waiting = new ArrayList<>();
        try (var c = db.getConnection(); var sql = c.createStatement()) {
            c.setAutoCommit(false);
            sql.execute("SET LOCAL idle_in_transaction_session_timeout = 0");
            sql.execute("SELECT 1 FROM ga_inventory WHERE id = " + ga + " FOR UPDATE");
            for (long user = 11; user <= 12; user++) {
                long u = user;
                waiting.add(CompletableFuture.supplyAsync(() -> tryHold(u)));
            }
            awaitInFlight("crowd", 2);

            var refused = tryHold(13);
            assertProblem(refused, 503, "too-busy");
            assertThat(refused.getHeaders().getFirst("Retry-After")).isEqualTo("1");
            assertProblem(call(HttpMethod.GET, "/api/events", 13, "-", null), 503, "too-busy");

            UUID order = order(mine, USER);
            assertThat(orderStatus(order)).isEqualTo("RESERVED");
            c.rollback();
        }
        for (var w : waiting) {
            assertThat(w.get().getStatusCode().value()).isEqualTo(201);
        }
        awaitInFlight("crowd", 0);
        assertThat(tryHold(13).getStatusCode().value()).isEqualTo(201);
    }

    /** Request lỗi, hay không có đường dẫn nào khớp, cũng phải trả chỗ. */
    @Test
    void failedRequestsGiveTheirPlaceBack() {
        for (int i = 0; i < 5; i++) {
            assertThat(call(HttpMethod.GET, "/api/performances/999999999999", USER, "-", null).getStatusCode().value()).isEqualTo(404);
            assertThat(call(HttpMethod.GET, "/no-such-page", USER, "-", null).getStatusCode().value()).isEqualTo(404);
            assertThat(call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER, "k" + i, Map.of("quantity", -1)).getStatusCode().is4xxClientError()).isTrue();
            assertThat(checkout(UUID.randomUUID(), USER, "k").getStatusCode().value()).isEqualTo(404);
        }
        awaitInFlight("crowd", 0);
        awaitInFlight("members", 0);
    }

    /** Người xem trực tiếp giữ kết nối hàng giờ mà không chiếm chỗ, và lúc rời đi không trả chỗ lần thứ hai. */
    @Test
    void liveViewersDoNotTakePlaces() throws Exception {
        List<Stream<String>> streams = new ArrayList<>();
        try (HttpClient client = HttpClient.newHttpClient()) {
            for (int i = 0; i < 4; i++) {
                var res = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/performances/" + perf + "/availability/stream")).build(),
                        HttpResponse.BodyHandlers.ofLines());
                assertThat(res.statusCode()).isEqualTo(200);
                streams.add(res.body());
                awaitInFlight("crowd", 0);
            }
            streams.forEach(Stream::close);
            client.shutdownNow();
        }
        await("viewers left", () -> {
            tryHold(21); // có thay đổi thì server mới biết người xem đã đi
            return meters.get("ticketing.seats.viewers").gauge().value() == 0;
        });
        awaitInFlight("crowd", 0);
    }

    private Set<String> apiPatterns() {
        return mappings.getHandlerMethods().keySet().stream().flatMap(m -> m.getPatternValues().stream()).filter(p -> p.startsWith("/api/")).collect(Collectors.toSet());
    }

    /** Bản nhiều vùng: cửa vào đếm đám đông thay cho app. */
    @Test
    void lanesMatchTheRegionEdge() throws IOException {
        String conf = Files.readString(Path.of("infra/region/edge.conf.template"));
        String map = conf.substring(conf.indexOf("$uri\" $crowd {"), conf.indexOf("limit_conn_zone"));
        var members = Pattern.compile("\"~(\\^local \\S+)\"").matcher(map).results().map(m -> Pattern.compile(m.group(1))).toList();
        assertThat(members).hasSize(2);
        assertThat(apiPatterns()).allSatisfy(pattern -> assertThat(members.stream().anyMatch(m -> m.matcher("local " + pattern.replaceAll("\\{[^}]+}", "1")).find()))
                .isEqualTo(InFlightLimit.startsWithAny(pattern, InFlightLimit.MEMBER_PATHS)));
    }

    /** Cùng một request phải vào cùng một nhóm, dù chạy monolith hay bản tách. */
    @Test
    void lanesMatchTheGateway() throws IOException {
        String conf = Files.readString(Path.of("infra/gateway/nginx.conf"));
        String front = conf.substring(conf.indexOf("listen 8080;"), conf.indexOf("listen 8081;"));
        var locations = Pattern.compile("location ~ (\\S+)\\s*\\{[^}]*?proxy_pass http://([a-z_$]+)").matcher(front).results()
                .map(m -> Map.entry(Pattern.compile(m.group(1)), m.group(2))).toList();
        assertThat(locations).hasSizeGreaterThan(8);

        Set<String> patterns = apiPatterns().stream().filter(p -> !p.contains("/queue") && !p.contains("/waiting-room")).collect(Collectors.toSet());
        assertThat(patterns).hasSizeGreaterThan(40);
        Map<String, String> different = new TreeMap<>();
        for (String pattern : patterns) {
            String path = pattern.replaceAll("\\{[^}]+}", "1");
            String upstream = locations.stream().filter(l -> l.getKey().matcher(path).find()).map(Map.Entry::getValue).findFirst().orElse("core_crowd");
            boolean member = InFlightLimit.startsWithAny(pattern, InFlightLimit.MEMBER_PATHS);
            if (member != (upstream.equals("core") || upstream.equals("inventory"))) {
                different.put(pattern, upstream);
            }
        }
        assertThat(different).isEmpty();
        assertThat(InFlightLimit.MEMBER_PATHS).allMatch(prefix -> patterns.stream().anyMatch(p -> p.startsWith(prefix)));
    }
}
