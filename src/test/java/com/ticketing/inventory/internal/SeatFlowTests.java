package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import com.ticketing.SaleFlowTest;
import com.ticketing.order.OrderApi.PaymentOutcome;

/** Vé có ghế qua HTTP: giữ, trả, bán, hết hạn, sơ đồ ghế. Chạy khi vé đứng dùng chiến lược mặc định và v3 (lớp con). */
@SuppressWarnings({ "unchecked", "rawtypes" })
abstract class SeatFlowTests extends SaleFlowTest {

    private static final int SEATS = ROWS * SEATS_PER_ROW;

    private Map seatMap() {
        return http.get().uri("/api/performances/{p}/seat-map", perf).retrieve().body(Map.class);
    }

    /** Ghế của khu VIP: [hàng][ghế]. */
    private long[][] seats() {
        var rows = (List<Map>) ((List<Map>) seatMap().get("sections")).getFirst().get("rows");
        return rows.stream().map(r -> ((List<Map>) r.get("seats")).stream().mapToLong(s -> ((Number) s.get("id")).longValue())
                .toArray()).toArray(long[][]::new);
    }

    private long vipZone() {
        return ((Number) ((List<Map>) seatMap().get("sections")).getFirst().get("priceZoneId")).longValue();
    }

    private ResponseEntity<Map> request(long user, String key, Object body) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/holds", user, key, body);
    }

    private ResponseEntity<Map> holdSeats(long user, Long... ids) {
        return request(user, UUID.randomUUID().toString(), Map.of("seatIds", List.of(ids)));
    }

    private ResponseEntity<Map> best(long user, int quantity) {
        return request(user, UUID.randomUUID().toString(),
                Map.of("bestAvailable", Map.of("priceZoneId", vipZone(), "quantity", quantity)));
    }

    private static UUID holdId(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(201);
        return UUID.fromString((String) res.getBody().get("holdId"));
    }

    private List<Long> unavailable() {
        Map body = http.get().uri("/api/performances/{p}/availability", perf).retrieve().body(Map.class);
        return ((List<Number>) body.get("unavailableSeatIds")).stream().map(Number::longValue).toList();
    }

    private void assertSeats(int available, int held, int sold) {
        Map report = http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class);
        assertThat((Map<String, Object>) report.get("seats")).as("%s", report).containsEntry("available", available)
                .containsEntry("held", held).containsEntry("sold", sold).containsEntry("mismatches", 0);
        awaitConsistentLedger();
    }

    // ---------- giữ ghế ----------

    @Test
    void holdsAllSeatsOrNone() {
        long[] row = seats()[0];
        String key = "seats-" + perf;
        var body = Map.of("seatIds", List.of(row[0], row[1]));
        UUID first = holdId(request(USER, key, body));
        var replay = request(USER, key, body);
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("holdId")).isEqualTo(first.toString());

        var lost = holdSeats(2, row[1], row[2]);
        assertProblem(lost, 409, "seat-unavailable");
        assertThat((List<Number>) lost.getBody().get("seatIds")).extracting(Number::longValue).containsExactly(row[1]);
        assertThat(unavailable()).containsExactly(row[0], row[1]); // ghế thứ hai của user 2 không bị giữ
        holdId(holdSeats(2, row[2], row[3], row[4], row[5])); // quota của lần hỏng đã được trả
        assertSeats(SEATS - 6, 6, 0);
    }

    /** Ghế cuối hàng bị kẹp thì không ai mua: báo cho người mua đổi chỗ thay vì để hàng ghế lỗ chỗ. */
    @Test
    void choicesThatLeaveASingleSeatAreRefused() {
        long[] row = seats()[0];
        var refused = holdSeats(USER, row[1], row[2]);
        assertProblem(refused, 422, "orphan-seat");
        assertThat((List<Number>) refused.getBody().get("seatIds")).extracting(Number::longValue).containsExactly(row[0]);
        UUID neighbours = holdId(holdSeats(USER, row[0], row[1], row[2]));
        assertProblem(holdSeats(2, row[4]), 422, "orphan-seat");
        call(HttpMethod.DELETE, "/api/holds/" + neighbours, USER, "unused", null);
        holdId(holdSeats(2, row[4])); // ghế vừa trả được tính ngay, dù ảnh chụp chung cũ tới một giây
        holdId(holdSeats(3, row[5], row[6], row[7], row[8])); // chỉ còn thừa một ghế: không tránh được
        assertSeats(SEATS - 5, 5, 0);
    }

    @Test
    void rejectsBadRequests() {
        long[] row = seats()[0];
        assertProblem(holdSeats(USER, row[0], row[0]), 400, "invalid-request");
        assertProblem(holdSeats(USER, row[0], 999_999_999L), 400, "invalid-request");
        assertProblem(request(USER, "none", Map.of()), 400, "invalid-request");
        assertProblem(request(USER, "empty", Map.of("seatIds", List.of())), 400, "invalid-request");
        assertProblem(request(USER, "both", Map.of("seatIds", List.of(row[0]), "gaInventoryId", ga, "quantity", 1)), 400,
                "invalid-request");
        assertProblem(request(USER, "zone", Map.of("bestAvailable", Map.of("priceZoneId", 999_999, "quantity", 1))), 400,
                "invalid-request");
        assertSeats(SEATS, 0, 0);
    }

    /** Vé đứng và ghế dùng chung giới hạn 4 vé, kể cả khi vé đứng được đếm ở Redis. */
    @Test
    void seatsAndStandingTicketsShareTheUserLimit() {
        long[] row = seats()[0];
        UUID standing = hold(USER, 2);
        assertProblem(holdSeats(USER, row[0], row[1], row[2]), 422, "limit-exceeded");
        awaitHoldInDatabase(standing);
        UUID seated = holdId(holdSeats(USER, row[0], row[1]));
        assertProblem(call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER, "over-" + perf,
                Map.of("gaInventoryId", ga, "quantity", 1)), 422, "limit-exceeded");

        assertThat(call(HttpMethod.DELETE, "/api/holds/" + seated, USER, "unused", null).getStatusCode().value()).isEqualTo(204);
        call(HttpMethod.DELETE, "/api/holds/" + seated, USER, "unused", null); // huỷ lần hai không trả quota hai lần
        hold(USER, 2);
        assertProblem(holdSeats(USER, row[0]), 422, "limit-exceeded");
        assertSeats(SEATS, 0, 0);
        awaitConsistent(CAPACITY - 4);
    }

    @Test
    void parallelRetriesOfOneRequestGetTheSameHold() throws Exception {
        long[] row = seats()[1];
        var body = Map.of("seatIds", List.of(row[0], row[1], row[2]));
        Set<Object> ids = ConcurrentHashMap.newKeySet();
        concurrently(i -> {
            var res = request(USER, "double-click-" + perf, body);
            assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isIn(200, 201);
            return ids.add(res.getBody().get("holdId"));
        }, 10);
        assertThat(ids).hasSize(1);
        assertSeats(SEATS - 3, 3, 0);
        hold(USER, 1); // quota chỉ bị tính một lần
        awaitConsistent(CAPACITY - 1);
    }

    @Test
    void bestAvailableGivesAdjacentSeatsUntilNoneAreLeft() {
        Set<Long> given = ConcurrentHashMap.newKeySet();
        long[][] rows = seats();
        for (int user = 10; user < 10 + ROWS * 3; user++) { // mỗi hàng 10 ghế chứa 3 nhóm 3 ghế
            var res = best(user, 3);
            holdId(res);
            var ids = ((List<Map>) res.getBody().get("items")).stream().map(i -> ((Number) i.get("seatId")).longValue()).sorted()
                    .toList();
            assertThat(List.of(rows)).anySatisfy(row -> {
                int at = java.util.Arrays.binarySearch(row, ids.getFirst());
                assertThat(at).isNotNegative();
                assertThat(ids).containsExactly(row[at], row[at + 1], row[at + 2]);
            });
            assertThat(given.addAll(ids)).isTrue();
        }
        assertThat(given).hasSize(27);
        assertProblem(best(50, 3), 409, "no-adjacent-seats");
        assertProblem(best(50, 4), 409, "sold-out");
        assertSeats(3, 27, 0);
    }

    // ---------- bán, hết hạn ----------

    @Test
    void paidSeatsAreSoldToTheOrder() {
        long[] row = seats()[0];
        UUID holdId = holdId(holdSeats(USER, row[4], row[5]));
        var created = checkout(holdId, USER, "co-" + holdId);
        assertThat(((Number) created.getBody().get("totalAmount")).longValue()).isEqualTo(2 * VIP_PRICE);
        assertThat((List<Map>) created.getBody().get("items")).extracting(i -> ((Number) i.get("seatId")).longValue())
                .containsExactlyInAnyOrder(row[4], row[5]);
        UUID orderId = UUID.fromString((String) created.getBody().get("orderId"));
        assertProblem(call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, "unused", null), 409, "hold-in-checkout");

        orders.startPayment(orderId, USER);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);
        assertThat(orders.paymentSucceeded(orderId)).isEqualTo(PaymentOutcome.PAID);
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        expiredSince(orderId, Duration.ofMinutes(10));
        sleep(600); // sweeper không được đụng ghế đã bán
        assertSeats(SEATS - 2, 0, 2);
        assertProblem(holdSeats(2, row[5]), 409, "seat-unavailable");
        assertProblem(holdSeats(USER, row[0], row[1], row[2]), 422, "limit-exceeded"); // vé đã mua vẫn tính vào giới hạn
        awaitConsistent(CAPACITY);
    }

    @Test
    void cancelledAndExpiredOrdersGiveSeatsAndQuotaBack() {
        long[] row = seats()[0];
        UUID cancelled = order(holdId(holdSeats(USER, row[0], row[1], row[2], row[3])), USER);
        assertThat(cancel(cancelled, USER).getBody()).containsEntry("status", "CANCELLED");
        UUID expired = order(holdId(holdSeats(USER, row[0], row[1], row[2], row[3])), USER);
        expiredSince(expired, Duration.ofSeconds(1));
        await("seats are free again", () -> unavailable().isEmpty() && orderStatus(expired).equals("EXPIRED"));
        await("quota is free again", () -> request(USER, UUID.randomUUID().toString(),
                Map.of("seatIds", List.of(row[0], row[1], row[2], row[3]))).getStatusCode().value() == 201);
        assertSeats(SEATS - 4, 4, 0);
        awaitConsistent(CAPACITY);
    }

    // ---------- sơ đồ ghế ----------

    @Test
    void seatMapIsCompressedAndCacheable() throws Exception {
        assertThat(seats()).hasDimensions(ROWS, SEATS_PER_ROW);
        try (HttpClient client = HttpClient.newHttpClient()) {
            URI uri = URI.create("http://localhost:" + port + "/api/performances/" + perf + "/seat-map");
            var full = client.send(HttpRequest.newBuilder(uri).header("Accept-Encoding", "gzip").build(), BodyHandlers.ofByteArray());
            assertThat(full.headers().firstValue("Content-Encoding")).contains("gzip");
            assertThat(full.headers().firstValue("Cache-Control").orElseThrow()).contains("max-age=86400", "public");
            byte[] json = new GZIPInputStream(new ByteArrayInputStream(full.body())).readAllBytes();
            assertThat(new String(json)).startsWith("{").contains("\"label\":\"A\"");
            String etag = full.headers().firstValue("ETag").orElseThrow();
            var again = client.send(HttpRequest.newBuilder(uri).header("If-None-Match", etag).build(), BodyHandlers.ofByteArray());
            assertThat(again.statusCode()).isEqualTo(304);
            assertThat(again.body()).isEmpty();
        }
        assertProblem(call(HttpMethod.GET, "/api/performances/99999999/seat-map", USER, "unused", null), 404, "not-found");
        assertProblem(call(HttpMethod.GET, "/api/performances/99999999/availability", USER, "unused", null), 404, "not-found");
    }

    @Test
    void viewersSeeSeatsBeingTakenAndFreed() throws Exception {
        long[] row = seats()[0];
        holdId(holdSeats(3, row[9]));
        List<String> events = java.util.Collections.synchronizedList(new ArrayList<>());
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/performances/" + perf
                    + "/availability/stream")).build(), BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            Thread reader = Thread.startVirtualThread(() -> {
                try (var in = new BufferedReader(new InputStreamReader(response.body()))) {
                    in.lines().filter(l -> l.startsWith("data:")).forEach(events::add);
                } catch (Exception e) {
                    // test đóng kết nối
                }
            });
            await("snapshot", () -> !events.isEmpty());
            assertThat(events.getFirst()).contains("\"unavailableSeatIds\":[" + row[9] + "]");
            UUID holdId = holdId(holdSeats(USER, row[0], row[1]));
            await("taken", () -> events.stream().anyMatch(e -> e.contains("\"taken\":[" + row[0] + "," + row[1] + "]")));
            call(HttpMethod.DELETE, "/api/holds/" + holdId, USER, "unused", null);
            await("freed", () -> events.stream().anyMatch(e -> e.contains("\"freed\":[" + row[0] + "," + row[1] + "]")));
            assertThat(events).hasSize(3); // không gửi gì khi không có gì đổi
            response.body().close();
            reader.join(Duration.ofSeconds(5));
        }
    }
}
