package com.ticketing.region;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;

import com.ticketing.shared.Ids;

/** Cửa vào vùng vn với file cấu hình thật; phía sau là một nginx đóng mọi vai, trả lại các header nó nhận được. Cụm 1 ghi ở vn, cụm 2 ghi ở eu. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EdgeRoutingTests {

    private static final String TOKEN = "edge-secret";

    private final Network network = Network.newNetwork();
    private final GenericContainer<?> backends = new GenericContainer<>("nginx:1.29-alpine").withNetwork(network)
            .withNetworkAliases("app-c1-vn", "app-c2-vn", "wan").withExposedPorts(8080).waitingFor(Wait.forListeningPort())
            .withCopyToContainer(Transferable.of("""
                    server { listen 8080; listen 8102;
                      location / { return 200 "port=$server_port cell=$http_x_cell edge=$http_x_from_edge ip=$http_x_forwarded_for region=$http_x_region_token"; } }"""),
                    "/etc/nginx/conf.d/default.conf");
    private final GenericContainer<?> edge = new GenericContainer<>("nginx:1.29-alpine").withNetwork(network).withExposedPorts(8080)
            .withEnv(Map.of("REGION", "vn", "HOME_CELL", "1", "PEER_PORT", "8102", "EDGE_TOKEN", TOKEN))
            .withCopyFileToContainer(MountableFile.forHostPath("infra/region/edge.conf.template"), "/etc/nginx/templates/default.conf.template")
            .withCopyFileToContainer(MountableFile.forHostPath("infra/region/writers.sh", 0755), "/docker-entrypoint.d/05-writers.sh")
            .waitingFor(Wait.forHttp("/edge/health"));
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    void start() {
        backends.start();
        edge.start();
    }

    @AfterAll
    void stop() {
        edge.stop();
        backends.stop();
        network.close();
    }

    @AfterEach
    void singleRegionIds() {
        Ids.useCell(0);
    }

    private HttpResponse<String> call(String method, String path, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://" + edge.getHost() + ":" + edge.getMappedPort(8080) + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String servedBy(HttpResponse<?> res) {
        return res.headers().firstValue("X-Served-By").orElse("none");
    }

    @ParameterizedTest
    @CsvSource({
            // ai cũng xem được: đọc ở bản sao tại chỗ, kể cả của cụm kia
            "GET, /api/performances/2000000000007, vn read-c2", "GET, /api/performances/2000000000007/availability, vn read-c2",
            "GET, /api/performances/2000000000007/availability/stream, vn read-c2", "GET, /api/performances/1000000000007/prices, vn read-c1",
            "GET, /api/events/2000000000007, vn read-c2", "GET, /api/events, vn read-c1", "GET, /api/events?cell=2, vn read-c2",
            // ghi, và việc của riêng một khách: tới nơi đang ghi
            "POST, /api/performances/2000000000007/holds, vn peer", "POST, /api/performances/1000000000007/holds, vn app-c1",
            "GET, /api/performances/2000000000007/queue/me, vn peer", "POST, /api/admin/performances/2000000000007/sale-phases, vn peer",
            "POST, /api/auth/login, vn app-c1", "POST, /api/auth/login?cell=2, vn peer", "POST, /api/payments/webhooks/mock?cell=2, vn peer",
            // ID từ trước khi có nhiều vùng, hoặc cụm không có thật
            "POST, /api/performances/7/holds, vn app-c1", "POST, /api/auth/login?cell=9, vn app-c1" })
    void theUrlDecidesWhereARequestGoes(String method, String path, String expected) throws Exception {
        assertThat(servedBy(call(method, path))).isEqualTo(expected);
    }

    @Test
    void routesTheIdsTheAppReallyMakes() throws Exception {
        for (int cell = 1; cell <= 2; cell++) {
            Ids.useCell(cell);
            String writer = cell == 1 ? "vn app-c1" : "vn peer";
            for (int i = 0; i < 40; i++) { // đủ để gặp mọi giá trị của chữ số ngẫu nhiên đứng sau số cụm
                UUID id = Ids.uuidV7();
                assertThat(servedBy(call("POST", "/api/holds/" + id + "/checkout"))).as("%s", id).isEqualTo(writer);
                assertThat(servedBy(call("GET", "/api/orders/" + id))).as("%s", id).isEqualTo(writer);
            }
            assertThat(servedBy(call("POST", "/api/performances/" + Ids.firstOf(cell) + "/holds"))).isEqualTo(writer);
        }
    }

    /** Request không có ID trong URL: cửa vào kia đã chọn cụm rồi thì phải theo, không thì tài khoản hay sự kiện mới rơi nhầm cụm. */
    @Test
    void theOtherEdgeKeepsItsChoiceOfCellAndIsNeverBounced() throws Exception {
        assertThat(call("POST", "/api/admin/events").body()).contains("cell=1");
        assertThat(call("POST", "/api/auth/login?cell=2").body()).contains("port=8102", "cell=2", "edge=" + TOKEN);
        assertThat(servedBy(call("POST", "/api/admin/events", "X-From-Edge", TOKEN, "X-Cell", "2"))).isEqualTo("vn app-c2");
        assertThat(servedBy(call("POST", "/api/performances/2000000000007/holds", "X-From-Edge", TOKEN))).as("không chuyển tiếp lần hai").isEqualTo("vn app-c2");
    }

    @Test
    void outsidersCannotPretendToBeAnEdge() throws Exception {
        var res = call("POST", "/api/admin/events", "X-From-Edge", "guess", "X-Cell", "2", "X-Forwarded-For", "6.6.6.6", "X-Region-Token", "guess");
        assertThat(servedBy(res)).isEqualTo("vn app-c1");
        assertThat(res.body()).contains("cell=1").doesNotContain("6.6.6.6", "guess");
        assertThat(call("POST", "/api/auth/login", "X-From-Edge", TOKEN, "X-Forwarded-For", "9.9.9.9").body()).contains("ip=9.9.9.9");
        for (String path : new String[] { "/internal/region/account-emails", "/actuator/health", "/mock-gateway/config", "/api/../internal/region/account-emails" }) {
            assertThat(call("POST", path).statusCode()).as(path).isEqualTo(404);
        }
    }
}
