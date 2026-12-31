package com.ticketing.ticketing.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;

import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.decoder.Decoder;
import com.ticketing.SaleFlowTest;

/** Từ đơn đã trả tiền tới lúc vào cửa. Job phát vé tắt trong test (config), nên test tự gọi {@code issueAll}. */
@SuppressWarnings({ "rawtypes", "unchecked" })
class TicketFlowTests extends SaleFlowTest {

    @Autowired
    TicketIssuer issuer;
    @Autowired
    TransactionTemplate tx;

    private UUID paidOrder(long user, int quantity) {
        return pay(order(hold(user, quantity), user), user);
    }

    private UUID pay(UUID orderId, long user) {
        orders.startPayment(orderId, user);
        orders.paymentSucceeded(orderId);
        return orderId;
    }

    private List<Map> tickets(UUID orderId, long user) {
        return (List<Map>) call(HttpMethod.GET, "/api/orders/" + orderId + "/tickets", user, "unused", null).getBody().get("tickets");
    }

    private Map issuedTicket(long user) {
        UUID orderId = paidOrder(user, 1);
        issuer.issueAll();
        return tickets(orderId, user).getFirst();
    }

    private static Map<String, Object> scan(Object qr, boolean admitted, Instant at) {
        return Map.of("scanId", UUID.randomUUID().toString(), "qr", qr, "scannedAt", at.toString(), "admitted", admitted);
    }

    private ResponseEntity<Map> send(String device, List<?> scans) {
        return http.post().uri("/api/gate/check-ins").body(Map.of("performanceId", perf, "device", device, "scans", scans)).retrieve().toEntity(Map.class);
    }

    private List<String> results(String device, List<?> scans) {
        var res = send(device, scans);
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
        return ((List<Map>) res.getBody().get("results")).stream().map(r -> (String) r.get("result")).toList();
    }

    private String online(Object qr) {
        return results("gate-1", List.of(scan(qr, false, Instant.now()))).getFirst();
    }

    private Map gateReport() {
        return http.get().uri("/api/admin/performances/" + perf + "/gate-report").retrieve().body(Map.class);
    }

    // ---------- phát vé ----------

    @Test
    void issuesOneSignedTicketPerSeatAndPerStandingPlace() throws Exception {
        UUID standing = paidOrder(USER, 2);
        var seats = call(HttpMethod.POST, "/api/performances/" + perf + "/holds", USER, UUID.randomUUID().toString(), Map.of("bestAvailable",
                Map.of("priceZoneId", jdbc.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = 'VIP'").param(perf).query(Long.class).single(),
                        "quantity", 2)));
        UUID seated = pay(order(UUID.fromString((String) seats.getBody().get("holdId")), USER), USER);
        UUID unpaid = order(hold(2, 1), 2);
        assertThat(tickets(standing, USER)).isEmpty();

        concurrently(i -> issuer.issueAll(), 6); // nhiều instance cùng chạy

        assertThat(orderStatus(standing)).isEqualTo("TICKET_ISSUED");
        assertThat(jdbc.sql("SELECT id FROM orders WHERE performance_id = ? AND paid_at IS NOT NULL").param(perf).query(UUID.class).list())
                .containsExactlyInAnyOrder(standing, seated); // dashboard chia doanh thu theo giờ này
        assertThat(tickets(standing, USER)).hasSize(2).allSatisfy(t -> assertThat(t.get("seatId")).isNull());
        assertThat(tickets(seated, USER)).hasSize(2).extracting(t -> t.get("seatId")).doesNotContainNull().doesNotHaveDuplicates();
        assertThat(tickets(unpaid, 2)).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM notification WHERE dedup_key IN (?, ?)").params("tickets:" + standing, "tickets:" + seated)
                .query(Long.class).single()).isEqualTo(2);
        assertThat(orders.paymentSucceeded(standing)).hasToString("PAID"); // webhook trùng đến sau khi có vé
        awaitConsistent(CAPACITY - 3);

        // Vé là của riêng người mua
        assertThat(tickets(standing, 2)).isEmpty();
        Object id = tickets(standing, USER).getFirst().get("id");
        assertThat(call(HttpMethod.GET, "/api/tickets/" + id + "/qr.svg", 2, "unused", null).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void theQrImageHoldsTheSignedContent() throws Exception {
        Map ticket = issuedTicket(USER);
        String svg = http.get().uri("/api/tickets/" + ticket.get("id") + "/qr.svg").header("X-User-Id", "" + USER).retrieve().body(String.class);
        var size = Pattern.compile("viewBox=\"0 0 (\\d+)").matcher(svg);
        assertThat(size.find()).isTrue();
        int margin = 4;
        var modules = new BitMatrix(Integer.parseInt(size.group(1)) - 2 * margin);
        var dots = Pattern.compile("M(\\d+) (\\d+)h1").matcher(svg);
        while (dots.find()) {
            modules.set(Integer.parseInt(dots.group(1)) - margin, Integer.parseInt(dots.group(2)) - margin);
        }
        assertThat(new Decoder().decode(modules).getText()).isEqualTo(ticket.get("qr"));
    }

    /** Dữ liệu sai của một đơn (ở đây: ghế đã có vé khác) không được chặn các đơn còn lại. */
    @Test
    void aBrokenOrderDoesNotBlockTheOthers() {
        UUID bad = paidOrder(2, 1);
        long item = jdbc.sql("SELECT id FROM order_item WHERE order_id = ?").param(bad).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO ticket (id, order_id, order_item_id, serial, user_id, performance_id, price_zone_id, qr)
                VALUES (?, ?, ?, 1, 2, ?, 1, 'x')""").params(UUID.randomUUID(), UUID.randomUUID(), item, -1).update();
        UUID good = paidOrder(USER, 1);
        issuer.issueAll();
        assertThat(orderStatus(good)).isEqualTo("TICKET_ISSUED");
        assertThat(tickets(good, USER)).hasSize(1);
        assertThat(tickets(bad, 2)).isEmpty();
        UUID next = paidOrder(3, 1);
        issuer.issueAll();
        assertThat(tickets(next, 3)).hasSize(1);
        jdbc.sql("DELETE FROM ticket WHERE performance_id = -1").update();
    }

    // ---------- soát vé ----------

    /** Máy quét chỉ có gói tải về lúc còn mạng: kiểm tra bằng thư viện chuẩn, không dùng code của server. */
    @Test
    void aScannerCanVerifyATicketWithOnlyThePublicKey() throws Exception {
        Map ticket = issuedTicket(USER);
        Map bundle = http.get().uri("/api/gate/performances/" + perf + "/bundle").retrieve().body(Map.class);
        Map key = ((List<Map>) bundle.get("keys")).getFirst();
        byte[] raw = Base64.getUrlDecoder().decode((String) ticket.get("qr"));
        assertThat(java.util.HexFormat.of().formatHex(raw, 1, 5)).isEqualTo(key.get("keyId"));
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode((String) key.get("publicKey")))));
        verifier.update(raw, 0, 45);
        assertThat(verifier.verify(raw, 45, 64)).isTrue();
        ByteBuffer b = ByteBuffer.wrap(raw, 5, 24);
        assertThat(new UUID(b.getLong(), b.getLong())).hasToString((String) ticket.get("id"));
        assertThat(b.getLong()).isEqualTo(perf);
    }

    @Test
    void aTicketOpensTheGateOnce() throws Exception {
        String qr = (String) issuedTicket(USER).get("qr");
        var answers = new ConcurrentLinkedQueue<String>();
        concurrently(i -> answers.addAll(results("gate-" + i, List.of(scan(qr, false, Instant.now())))), 20);
        assertThat(answers).filteredOn("ACCEPTED"::equals).hasSize(1);
        assertThat(answers).filteredOn("ALREADY_USED"::equals).hasSize(19);
        assertThat(gateReport()).containsEntry("checkedIn", 1).containsEntry("incidents", List.of()); // không ai lọt vào
    }

    @Test
    void repeatingTheSameScanGetsTheSameAnswer() throws Exception {
        var scan = scan(issuedTicket(USER).get("qr"), false, Instant.now());
        var answers = new ConcurrentLinkedQueue<String>();
        concurrently(i -> answers.addAll(results("gate-1", List.of(scan))), 10);
        assertThat(answers).hasSize(10).containsOnly("ACCEPTED");
    }

    @Test
    void badTicketsAreTurnedAway() {
        Map ticket = issuedTicket(USER);
        String qr = (String) ticket.get("qr");
        assertThat(online("not a ticket")).isEqualTo("INVALID_QR");
        assertThat(online(qr.substring(0, 20) + (qr.charAt(20) == 'A' ? 'B' : 'A') + qr.substring(21))).isEqualTo("INVALID_QR");
        long here = perf;
        long hereGa = ga;
        createPerformanceOnSale();
        assertThat(online(qr)).isEqualTo("WRONG_PERFORMANCE");
        perf = here;
        ga = hereGa;

        http.post().uri("/api/admin/tickets/" + ticket.get("id") + "/revoke").retrieve().toBodilessEntity();
        assertThat(online(qr)).isEqualTo("REVOKED");
        assertThat((List<String>) http.get().uri("/api/gate/performances/" + perf + "/bundle").retrieve().body(Map.class).get("revokedTicketIds"))
                .containsExactly((String) ticket.get("id"));

        Map used = issuedTicket(2);
        assertThat(online(used.get("qr"))).isEqualTo("ACCEPTED");
        assertThat(http.post().uri("/api/admin/tickets/" + used.get("id") + "/revoke").retrieve().toEntity(Map.class).getBody())
                .containsEntry("title", "ticket-already-used");
        jdbc.sql("DELETE FROM ticket WHERE id = ?").param(UUID.fromString((String) used.get("id"))).update();
        assertThat(online(used.get("qr"))).isEqualTo("UNKNOWN_TICKET");

        var twice = scan(qr, false, Instant.now());
        assertThat(send("gate-1", List.of(twice, twice)).getStatusCode().value()).isEqualTo(400);
        assertThat(send("gate-1", List.of()).getStatusCode().value()).isEqualTo(400);
    }

    /** Hai máy offline và một máy online cùng gặp các bản sao của vé: ai cũng cho vào, đồng bộ xong thì đếm đúng số người vào thừa. */
    @Test
    void offlineScansAreReconciledLater() throws Exception {
        List<Object> qrs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            qrs.add(issuedTicket(300 + i).get("qr"));
        }
        Instant doors = Instant.now().minusSeconds(3_600);
        var a = new ArrayList<Map<String, Object>>();
        var b = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 6; i++) {
            a.add(scan(qrs.get(i), true, doors.plusSeconds(i)));
        }
        b.add(scan(qrs.get(0), true, doors.plusSeconds(100)));
        b.add(scan(qrs.get(1), true, doors.plusSeconds(101)));
        assertThat(online(qrs.get(5))).isEqualTo("ACCEPTED"); // trước khi máy A có mạng lại

        concurrently(i -> results(i % 2 == 0 ? "offline-a" : "offline-b", i % 2 == 0 ? a : b), 8); // gửi lại nhiều lần, chen nhau

        Map report = gateReport();
        assertThat(report).containsEntry("checkedIn", 6);
        // Vé 0 và 1: A và B; vé 5: A và máy online. Ba người vào thừa, dù mỗi lô được gửi bốn lần.
        assertThat((List<Map>) report.get("incidents")).hasSize(3).allSatisfy(i -> assertThat(i.get("reason")).isEqualTo("ALREADY_USED"));
        assertThat(online(qrs.get(2))).isEqualTo("ALREADY_USED");
    }

    @Test
    void withinOneBatchTheEarlierScanCounts() {
        Object qr = issuedTicket(USER).get("qr");
        Instant doors = Instant.now().minusSeconds(600);
        assertThat(results("offline", List.of(scan(qr, true, doors.plusSeconds(5)), scan(qr, true, doors)))).containsExactly("ALREADY_USED", "ACCEPTED");
        String revoked = (String) issuedTicket(2).get("qr");
        jdbc.sql("UPDATE ticket SET status = 'VOID' WHERE qr = ?").param(revoked).update();
        assertThat(results("offline", List.of(scan(revoked, true, doors)))).containsExactly("REVOKED");
        assertThat((List<Map>) gateReport().get("incidents")).extracting(i -> i.get("reason")).containsExactlyInAnyOrder("ALREADY_USED", "REVOKED");
    }

    // ---------- máy quét biết vé đã dùng ở cổng khác ----------

    private Map bundle(Object since) {
        return http.get().uri("/api/gate/performances/" + perf + "/bundle" + (since == null ? "" : "?since=" + since)).retrieve().body(Map.class);
    }

    private static Map<String, List<String>> usedIn(Map bundle) {
        return ((List<Map>) bundle.get("used")).stream().collect(Collectors.toMap(u -> (String) u.get("by"), u -> (List<String>) u.get("ticketIds")));
    }

    @Test
    void aScannerLearnsWhatOtherGatesDidSinceItLastAsked() {
        var tickets = List.of(issuedTicket(1), issuedTicket(2), issuedTicket(3), issuedTicket(4));
        var ids = tickets.stream().map(t -> (String) t.get("id")).toList();
        results("Cổng A", List.of(scan(tickets.get(0).get("qr"), false, Instant.now())));
        Map first = bundle(null);
        assertThat(first).containsEntry("complete", true).containsEntry("revokedTicketIds", List.of());
        assertThat(usedIn(first)).isEqualTo(Map.of("Cổng A", List.of(ids.get(0))));

        // Cổng B mất mạng từ một giờ trước, giờ mới báo về: giờ quét cũ hơn lần hỏi trước, vẫn phải thấy.
        Instant before = Instant.now().minusSeconds(3_600).truncatedTo(ChronoUnit.MILLIS);
        results("Cổng B", List.of(scan(tickets.get(1).get("qr"), true, before)));
        http.post().uri("/api/admin/tickets/" + ids.get(2) + "/revoke").retrieve().toBodilessEntity();
        Map second = bundle(first.get("cursor"));
        assertThat(second).containsEntry("complete", false).containsEntry("revokedTicketIds", List.of(ids.get(2)));
        assertThat(usedIn(second)).containsEntry("Cổng B", List.of(ids.get(1)));
        assertThat((List<Map>) second.get("used")).filteredOn(u -> u.get("by").equals("Cổng B")).first()
                .satisfies(u -> assertThat(u.get("at")).isEqualTo(List.of(before.toEpochMilli())));

        // Mốc của DB khác, hoặc mốc hỏng: trả lại từ đầu, không được im lặng bỏ sót
        String cursor = (String) second.get("cursor");
        for (String bad : List.of("0000000F" + cursor.substring(8), cursor.substring(0, 9) + "999999999999", "x", "")) {
            Map all = bundle(bad);
            assertThat(all).as(bad).containsEntry("complete", true);
            assertThat(usedIn(all)).as(bad).hasSize(2);
        }
    }

    /** Transaction bắt đầu trước mà COMMIT sau lần hỏi: mốc phải lùi lại để lần sau còn thấy nó. */
    @Test
    void aSlowCheckInIsNotSkipped() {
        var slow = UUID.fromString((String) issuedTicket(1).get("id"));
        Object quick = issuedTicket(2).get("qr");
        String cursor = tx.execute(s -> {
            jdbc.sql("UPDATE ticket SET status = 'VOID' WHERE id = ?").param(slow).update();
            results("Cổng A", List.of(scan(quick, false, Instant.now()))); // mã transaction lớn hơn, COMMIT trước
            Map seen = bundle(null);
            assertThat(seen).containsEntry("revokedTicketIds", List.of());
            assertThat(usedIn(seen)).containsKey("Cổng A");
            return (String) seen.get("cursor");
        });
        assertThat(bundle(cursor)).containsEntry("complete", false).containsEntry("revokedTicketIds", List.of(slow.toString()));
    }
}
