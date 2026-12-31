package com.ticketing.changes.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;
import com.ticketing.order.InventorySteps;

/** Huỷ, dời suất diễn và trả vé qua HTTP, tiền đi qua cổng giả lập (ADR-0026). Lớp con chọn chiến lược trừ kho. */
@TestPropertySource(properties = { "ticketing.tickets.issuing=true", "ticketing.tickets.issue-interval=50ms", "ticketing.resale.sweeper-interval=200ms",
        "ticketing.resale.payout-interval=200ms", "ticketing.payment.reconcile-after=2s", "ticketing.payment.job-interval=200ms",
        "ticketing.changes.interval=100ms", "ticketing.changes.recheck=200ms", "ticketing.changes.settle-after=1s" })
@SuppressWarnings({ "rawtypes", "unchecked" })
abstract class ShowChangeFlowTests extends SaleFlowTest {

    static final long ALICE = 3001;
    static final long BOB = 3002;
    static final long CAROL = 3003;
    static final long ADMIN = 99;

    @Autowired
    InventorySteps steps;
    @Autowired
    TransactionTemplate tx;

    @BeforeEach
    void freshStart() {
        gateway(0, 0);
        jdbc.sql("DELETE FROM notification").update();
    }

    void gateway(double failureRate, double dropWebhookRate) {
        http.put().uri("/mock-gateway/config").body(Map.of("latencyMs", 0, "failureRate", failureRate, "duplicateWebhookRate", 0.5,
                "webhookDelayMs", 0, "dropWebhookRate", dropWebhookRate)).retrieve().toBodilessEntity();
    }

    ResponseEntity<Map> post(String path, long user, Object body) {
        return call(HttpMethod.POST, path, user, UUID.randomUUID().toString(), body);
    }

    ResponseEntity<Map> get(String path, long user) {
        return call(HttpMethod.GET, path, user, "unused", null);
    }

    static Map ok(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().is2xxSuccessful()).as("%s", res.getBody()).isTrue();
        return res.getBody();
    }

    static UUID uuid(Object id) {
        return UUID.fromString((String) id);
    }

    UUID orderOf(UUID ticket) {
        return jdbc.sql("SELECT order_id FROM ticket WHERE id = ?").param(ticket).query(UUID.class).single();
    }

    UUID vipHold(long user, int quantity) {
        long zone = jdbc.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = 'VIP'").param(perf).query(Long.class).single();
        return uuid(ok(post("/api/performances/" + perf + "/holds", user, Map.of("bestAvailable", Map.of("priceZoneId", zone, "quantity", quantity))))
                .get("holdId"));
    }

    UUID checkedOut(UUID holdId, long user, String voucher) {
        return uuid(ok(post("/api/holds/" + holdId + "/checkout", user, voucher == null ? null : Map.of("voucherCode", voucher))).get("orderId"));
    }

    /** Đơn 0 đồng chốt ngay lúc này, mà ở v3 hold có thể chưa kịp vào Postgres: gửi lại, như trang mua vé vẫn làm. */
    Map startPayment(UUID orderId, long user) {
        var last = new ResponseEntity[1];
        await("hold settled", () -> {
            last[0] = post("/api/orders/" + orderId + "/payments", user, null);
            return !(last[0].getBody() instanceof Map<?, ?> body && "hold-not-settled".equals(body.get("title")));
        });
        return ok(last[0]);
    }

    void pay(Map payment) {
        if (payment.get("redirectUrl") == null) {
            assertThat(payment).as("đơn 0 đồng không qua cổng").containsEntry("amount", 0).containsEntry("status", "SUCCEEDED");
            return;
        }
        ok(http.post().uri(payment.get("redirectUrl") + "?outcome=SUCCESS").retrieve().toEntity(Map.class));
    }

    String statusOf(UUID orderId) {
        return jdbc.sql("SELECT status FROM orders WHERE id = ?").param(orderId).query(String.class).single();
    }

    UUID bought(UUID holdId, long user, String voucher) {
        UUID orderId = checkedOut(holdId, user, voucher);
        pay(startPayment(orderId, user));
        await("tickets issued", () -> statusOf(orderId).equals("TICKET_ISSUED"));
        return orderId;
    }

    List<UUID> ticketsOf(UUID orderId, long user) {
        return ((List<Map>) get("/api/orders/" + orderId + "/tickets", user).getBody().get("tickets")).stream().map(t -> uuid(t.get("id"))).toList();
    }

    List<UUID> tickets(long user, int quantity) {
        return ticketsOf(bought(hold(user, quantity), user, null), user);
    }

    Map ticket(UUID id, long user) {
        return get("/api/tickets/" + id, user).getBody();
    }

    String scan(Object qr) {
        var body = Map.of("performanceId", perf, "device", "gate-1", "scans", List.of(Map.of("scanId", UUID.randomUUID().toString(), "qr", qr,
                "scannedAt", Instant.now().toString(), "admitted", false)));
        return (String) ((List<Map>) ok(http.post().uri("/api/gate/check-ins").body(body).retrieve().toEntity(Map.class)).get("results")).getFirst().get("result");
    }

    UUID listed(UUID ticket, long seller, long price) {
        return uuid(ok(post("/api/tickets/" + ticket + "/resale", seller, Map.of("price", price))).get("listingId"));
    }

    UUID reserved(UUID listing, long buyer) {
        return uuid(ok(post("/api/resale/listings/" + listing + "/orders", buyer, null)).get("orderId"));
    }

    Map resalePayment(UUID order, long buyer) {
        return ok(post("/api/resale/orders/" + order + "/payments", buyer, null));
    }

    Map resaleOrder(UUID order, long buyer) {
        return get("/api/resale/orders/" + order, buyer).getBody();
    }

    /** @return vé của người mua */
    UUID purchase(UUID order, long buyer) {
        pay(resalePayment(order, buyer));
        await("resale order paid", () -> resaleOrder(order, buyer).get("status").equals("PAID"));
        return uuid(resaleOrder(order, buyer).get("ticketId"));
    }

    String payoutStatus(UUID order) {
        return jdbc.sql("SELECT status FROM resale_payout WHERE order_id = ?").param(order).query(String.class).single();
    }

    String voucher(int percentOff) {
        String code = "V" + percentOff + "-" + perf;
        admin("/api/admin/vouchers", Map.of("code", code, "percentOff", percentOff, "total", 10, "startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(600).toString()));
        return code;
    }

    List<String> mail(long user) {
        return jdbc.sql("SELECT subject FROM notification WHERE user_id = ? ORDER BY id").param(user).query(String.class).list();
    }

    /** Tiền cổng còn giữ của một đơn (mua lần đầu hoặc mua lại). */
    long kept(UUID orderId) {
        return jdbc.sql("""
                SELECT coalesce(sum(g.amount - g.refunded_amount), 0) FROM mock_gateway_payment g JOIN payment p ON p.id = g.merchant_ref
                WHERE p.order_id = ? AND g.status IN ('SUCCEEDED', 'REFUNDED')""").param(orderId).query(Long.class).single();
    }

    ResponseEntity<Map> cancelShow() {
        return post("/api/admin/performances/" + perf + "/cancel", ADMIN, Map.of("reason", "Bão số 9"));
    }

    ResponseEntity<Map> reschedule(Instant startsAt, Instant refundUntil) {
        var body = new java.util.HashMap<String, Object>(Map.of("reason", "Đổi sân", "startsAt", startsAt.toString()));
        if (refundUntil != null) {
            body.put("refundUntil", refundUntil.toString());
        }
        return post("/api/admin/performances/" + perf + "/reschedule", ADMIN, body);
    }

    ResponseEntity<Map> window(Instant closesAt, int fee) {
        return call(HttpMethod.PUT, "/api/admin/performances/" + perf + "/refund-window", ADMIN, "unused", Map.of("closesAt", closesAt.toString(), "feePercent", fee));
    }

    void returnsOpen(int fee) {
        ok(window(Instant.now().plusSeconds(3_600), fee));
    }

    ResponseEntity<Map> giveBack(UUID ticket, long user) {
        return post("/api/tickets/" + ticket + "/refund", user, null);
    }

    List<Map> changes() {
        return (List<Map>) get("/api/admin/performances/" + perf + "/changes", ADMIN).getBody().get("changes");
    }

    void awaitChangesDone() {
        await("changes done", () -> changes().stream().allMatch(c -> c.get("doneAt") != null));
        Map last = changes().getLast(); // thay đổi bị cái sau đè lên thì xong ngay
        assertThat(Instant.parse((String) last.get("doneAt"))).as("chờ những request đã đọc trạng thái cũ")
                .isAfter(Instant.parse((String) last.get("createdAt")).plusSeconds(1));
    }

    void awaitInvariants() {
        await("invariants ok " + report(), () -> Boolean.TRUE.equals(report().get("ok")));
    }

    Map report() {
        return http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class);
    }

    // ---------- huỷ ----------

    /** Mỗi người đang ở một bước khác nhau của việc mua vé. Huỷ xong thì không ai còn vé, không ai mất tiền. */
    @Test
    void cancellingTheShowGivesEveryoneTheirMoneyBack() {
        String half = voucher(50);
        UUID standing = bought(hold(ALICE, 2), ALICE, half);
        UUID seated = bought(vipHold(BOB, 2), BOB, null);
        UUID free = bought(hold(CAROL, 1), CAROL, voucher(100));
        UUID basket = hold(4001, 1);
        UUID unpaid = checkedOut(hold(4002, 1), 4002, half);
        UUID atGateway = checkedOut(hold(4003, 1), 4003, null);
        Map paymentPage = startPayment(atGateway, 4003);
        UUID neverPaid = checkedOut(hold(4004, 1), 4004, null);
        startPayment(neverPaid, 4004);
        var aliceTickets = ticketsOf(standing, ALICE);
        Object qr = ticket(aliceTickets.get(0), ALICE).get("qr");
        Object used = ticket(ticketsOf(seated, BOB).get(0), BOB).get("qr");
        assertThat(scan(used)).isEqualTo("ACCEPTED"); // mở cổng rồi mới huỷ

        jdbc.sql("INSERT INTO waiting_room (performance_id, opens_at, admit_per_second, max_active, pass_ttl_seconds) VALUES (?, now(), 1, 1, 60)").param(perf).update();
        Map change = ok(cancelShow());
        await("waiting room closed", () -> jdbc.sql("SELECT count(*) FROM waiting_room WHERE performance_id = ?").param(perf).query(Integer.class).single() == 0);
        assertThat(change).containsEntry("kind", "CANCELLED").containsEntry("madeBy", (int) ADMIN).containsEntry("reason", "Bão số 9");
        assertProblem(post("/api/performances/" + perf + "/holds", 4005, Map.of("gaInventoryId", ga, "quantity", 1)), 403, "sale-not-open");
        assertProblem(checkout(basket, 4001, "basket-" + perf), 409, "performance-cancelled");
        assertThat(post("/api/orders/" + unpaid + "/payments", 4002, null).getStatusCode().value()).isEqualTo(409);
        assertProblem(giveBack(aliceTickets.get(0), ALICE), 409, "performance-cancelled");
        assertThat(ok(cancelShow()).get("id")).as("bấm hai lần").isEqualTo(change.get("id"));
        assertProblem(reschedule(Instant.now().plus(Duration.ofDays(9)), null), 409, "performance-cancelled");

        await("issued orders refunded", () -> List.of(standing, seated, free).stream().allMatch(o -> statusOf(o).equals("REFUNDED")));
        await("unpaid order cancelled", () -> statusOf(unpaid).equals("CANCELLED"));
        assertThat(ticket(aliceTickets.get(0), ALICE)).containsEntry("status", "VOID");
        assertThat(scan(qr)).isEqualTo("REVOKED");
        sleep(1_500);
        assertThat(changes().getFirst().get("doneAt")).as("còn người đang ở trang thanh toán").isNull();
        pay(paymentPage); // tiền về sau khi huỷ
        await("late money refunded", () -> statusOf(atGateway).equals("REFUNDED"));
        expiredSince(neverPaid, Duration.ofMinutes(10));
        awaitChangesDone();
        await("all money sent back", () -> List.of(standing, seated, free, atGateway).stream().allMatch(o -> kept(o) == 0));
        awaitInvariants();
        assertThat(jdbc.sql("SELECT string_agg(DISTINCT status, ',') FROM payment WHERE order_id IN (?, ?, ?, ?)").params(standing, seated, free, atGateway)
                .query(String.class).single()).isEqualTo("REFUNDED");
        assertThat(jdbc.sql("SELECT status FROM ticket WHERE id = ?").param(ticketsOf(seated, BOB).get(0)).query(String.class).single()).isEqualTo("CHECKED_IN");
        assertThat(jdbc.sql("SELECT remaining FROM voucher WHERE code = ?").param(half).query(Integer.class).single()).as("lượt voucher được trả lại").isEqualTo(10);
        assertThat(mail(ALICE)).containsOnlyOnce("Suất diễn bị huỷ: Concert").containsOnlyOnce("Đã hoàn tiền cho đơn " + standing);
        assertThat(mail(CAROL)).containsOnlyOnce("Suất diễn bị huỷ: Concert").noneMatch(s -> s.startsWith("Đã hoàn tiền"));
        assertThat(get("/api/orders/" + standing, ALICE).getBody()).containsEntry("status", "REFUNDED");
    }

    /** Đơn được trả tiền, phát vé và huỷ cùng lúc: lệnh hoàn không được sót cũng không được lặp. */
    @Test
    void cancellingWhilePeoplePay() throws Exception {
        int buyers = 24;
        var orders = new ArrayList<UUID>();
        var pages = new ArrayList<Map>();
        for (int i = 0; i < buyers; i++) {
            orders.add(checkedOut(i % 3 == 0 ? vipHold(5000 + i, 1) : hold(5000 + i, 2), 5000 + i, null));
            pages.add(startPayment(orders.get(i), 5000 + i));
        }
        concurrently(i -> {
            sleep(i * 6L);
            if (i == buyers / 2) {
                ok(cancelShow());
            }
            pay(pages.get(i));
            return null;
        }, buyers);
        awaitChangesDone();
        assertThat(orders).allSatisfy(o -> assertThat(statusOf(o)).isEqualTo("REFUNDED"));
        await("all money sent back", () -> orders.stream().allMatch(o -> kept(o) == 0));
        assertThat(jdbc.sql("SELECT count(*) FROM refund r JOIN payment p ON p.id = r.payment_id JOIN orders o ON o.id = p.order_id WHERE o.performance_id = ?")
                .param(perf).query(Integer.class).single()).isEqualTo(buyers);
        awaitInvariants();
    }

    // ---------- trả vé ----------

    @Test
    void aReturnedTicketGoesBackOnSale() {
        returnsOpen(10);
        var ga = tickets(ALICE, 4);
        UUID seatOrder = bought(vipHold(BOB, 2), BOB, null);
        UUID seat = ticketsOf(seatOrder, BOB).get(0);
        UUID order = jdbc.sql("SELECT order_id FROM ticket WHERE id = ?").param(ga.get(0)).query(UUID.class).single();
        Object qr = ticket(ga.get(0), ALICE).get("qr");
        Object place = ticket(seat, BOB).get("seatId");
        awaitConsistent(CAPACITY - 4);
        assertThat(post("/api/performances/" + perf + "/holds", ALICE, Map.of("gaInventoryId", this.ga, "quantity", 1)).getBody())
                .containsEntry("title", "limit-exceeded");

        assertThat(ok(giveBack(ga.get(0), ALICE))).containsEntry("amount", (int) (PRICE * 9 / 10)).containsEntry("fee", (int) (PRICE / 10)).containsEntry("currency", "VND");
        assertThat(ok(giveBack(ga.get(0), ALICE))).as("bấm lại").containsEntry("amount", (int) (PRICE * 9 / 10));
        ok(giveBack(seat, BOB));
        assertThat(ticket(ga.get(0), ALICE)).containsEntry("status", "VOID");
        assertThat(ticket(ga.get(1), ALICE)).containsEntry("status", "ISSUED");
        assertThat(scan(qr)).isEqualTo("REVOKED");
        awaitConsistent(CAPACITY - 3);
        await("money sent", () -> ok(get("/api/tickets/" + ga.get(0) + "/refund", ALICE)).get("status").equals("SENT"));
        assertThat(kept(order)).isEqualTo(PRICE * 4 - PRICE * 9 / 10);
        assertThat(statusOf(order)).isEqualTo("TICKET_ISSUED");
        assertThat(mail(ALICE)).containsOnlyOnce("Đã hoàn tiền cho đơn " + order);
        assertProblem(giveBack(ga.get(1), BOB), 404, "not-found");
        assertThat(get("/api/tickets/" + ga.get(0) + "/refund", BOB).getStatusCode().value()).isEqualTo(404);

        // Chỗ vừa trả bán được cho người khác, và hạn mức của người trả cũng được trả lại
        assertThat(tickets(ALICE, 1)).hasSize(1);
        UUID next = bought(uuid(ok(post("/api/performances/" + perf + "/holds", CAROL, Map.of("seatIds", List.of(place)))).get("holdId")), CAROL, null);
        assertThat(ticket(ticketsOf(next, CAROL).getFirst(), CAROL)).containsEntry("seatId", place).containsEntry("status", "ISSUED");
        vipHold(BOB, 3); // hệ thống chọn ghế ngẫu nhiên, nên phải sau khi CAROL lấy đúng ghế vừa trả
        awaitConsistent(CAPACITY - 4);
        awaitInvariants();
    }

    /** Trả hết từng vé một, giữ phí; rồi suất diễn huỷ thì cả phí cũng được trả. */
    @Test
    void cancellingAfterReturnsPaysOnlyWhatIsLeft() {
        returnsOpen(10);
        UUID order = bought(hold(ALICE, 3), ALICE, null);
        UUID all = bought(hold(BOB, 1), BOB, null);
        ok(giveBack(ticketsOf(order, ALICE).get(1), ALICE));
        ok(giveBack(ticketsOf(all, BOB).get(0), BOB));
        await("refunds sent", () -> kept(all) == PRICE / 10 && kept(order) == PRICE * 2 + PRICE / 10);
        awaitConsistent(CAPACITY - 2);
        awaitInvariants();
        ok(cancelShow());
        awaitChangesDone();
        await("the fees too", () -> kept(all) == 0 && kept(order) == 0);
        awaitInvariants();
        assertThat(jdbc.sql("SELECT array_agg(r.amount ORDER BY r.created_at, r.amount)::text FROM refund r JOIN payment p ON p.id = r.payment_id WHERE p.order_id = ?")
                .param(order).query(String.class).single()).isEqualTo("{%d,%d}".formatted(PRICE * 9 / 10, PRICE * 2 + PRICE / 10));
    }

    @Test
    void clickingTwiceReturnsOnce() throws Exception {
        returnsOpen(0);
        var mine = tickets(ALICE, 4);
        var statuses = java.util.concurrent.ConcurrentHashMap.<Integer>newKeySet();
        concurrently(i -> statuses.add(giveBack(mine.get(i % 4), ALICE).getStatusCode().value()), 40);
        assertThat(statuses).containsExactly(200);
        await("all money back", () -> kept(jdbc.sql("SELECT order_id FROM ticket WHERE id = ?").param(mine.get(0)).query(UUID.class).single()) == 0);
        awaitConsistent(CAPACITY);
        awaitInvariants();
        assertThat(tickets(ALICE, 4)).as("cả hạn mức mỗi người").hasSize(4);
    }

    @Test
    void returningWhileTheShowIsCancelled() throws Exception {
        returnsOpen(20);
        var mine = new ArrayList<UUID>();
        for (int i = 0; i < 6; i++) {
            mine.addAll(tickets(6000 + i, 4));
        }
        var returned = new AtomicInteger();
        concurrently(i -> {
            if (i == 24) {
                sleep(15);
                return ok(cancelShow());
            }
            sleep(i * 2L);
            int answer = giveBack(mine.get(i), 6000 + i / 4).getStatusCode().value();
            assertThat(answer).isIn(200, 409);
            return returned.addAndGet(answer == 200 ? 1 : 0);
        }, 25);
        awaitChangesDone();
        await("nobody lost money", () -> jdbc.sql("""
                SELECT sum(g.amount - g.refunded_amount) FROM mock_gateway_payment g JOIN payment p ON p.id = g.merchant_ref JOIN orders o ON o.id = p.order_id
                WHERE o.performance_id = ?""").param(perf).query(Long.class).single() == 0);
        assertThat(jdbc.sql("SELECT count(*) FROM ticket_return WHERE performance_id = ?").param(perf).query(Integer.class).single()).isEqualTo(returned.get());
        awaitInvariants();
    }

    /** Lệnh trả vé về kho đến hai lần (Kafka giao lại): kho chỉ cộng một. */
    @Test
    void theSameTicketIsRestockedOnce() {
        returnsOpen(0);
        var mine = tickets(ALICE, 2);
        UUID holdId = jdbc.sql("SELECT hold_id FROM orders WHERE id = ?").param(orderOf(mine.get(0))).query(UUID.class).single();
        ok(giveBack(mine.get(0), ALICE));
        for (int i = 0; i < 3; i++) {
            tx.executeWithoutResult(s -> steps.returnTicket(mine.get(0), holdId, null));
        }
        awaitConsistent(CAPACITY - 1);
        // Lệnh nói về vé không có trong hold thì bỏ qua, không ném lỗi: ném lỗi là chặn mọi lệnh nằm sau
        tx.executeWithoutResult(s -> steps.returnTicket(UUID.randomUUID(), UUID.randomUUID(), null));
        awaitConsistent(CAPACITY - 1);
    }

    // ---------- dời ----------

    @Test
    void ticketsSurviveANewDate() {
        var mine = tickets(ALICE, 2);
        UUID listing = listed(mine.get(1), ALICE, PRICE - 1_000);
        UUID trade = reserved(listing, BOB);
        UUID bobs = purchase(trade, BOB);
        UUID waiting = listed(mine.get(0), ALICE, PRICE);
        Instant now = Instant.now();
        Instant moved = now.plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);

        assertProblem(giveBack(mine.get(0), ALICE), 409, "returns-closed");
        assertThat(ok(reschedule(moved, null))).containsEntry("kind", "RESCHEDULED").containsEntry("newStartsAt", moved.toString());
        assertThat(get("/api/performances/" + perf, ALICE).getBody()).containsEntry("startsAt", moved.toString());
        awaitChangesDone();
        assertThat(jdbc.sql("SELECT due_at FROM resale_payout WHERE order_id = ?").param(trade).query(java.sql.Timestamp.class).single().toInstant())
                .isEqualTo(moved.plus(Duration.ofHours(24)));
        assertThat(jdbc.sql("SELECT closes_at FROM resale_listing WHERE id = ?").param(waiting).query(java.sql.Timestamp.class).single().toInstant())
                .isEqualTo(moved.minus(Duration.ofHours(2)));
        assertThat(List.of(ALICE, BOB)).allSatisfy(u -> assertThat(mail(u)).containsOnlyOnce("Suất diễn đổi giờ: Concert"));
        Map window = ok(get("/api/performances/" + perf + "/refund-window", ALICE));
        assertThat(window).containsEntry("feePercent", 0);
        assertThat(Instant.parse((String) window.get("closesAt"))).isBetween(now.plus(Duration.ofDays(14)), now.plus(Duration.ofDays(14)).plusSeconds(60));

        // Người mua lại nhận đúng số tiền mình trả, ở đơn mua lại; người bán vẫn được nhận tiền
        ok(giveBack(bobs, BOB));
        ok(giveBack(mine.get(0), ALICE)); // đang rao bán: tin tự rút
        assertThat(jdbc.sql("SELECT status FROM resale_listing WHERE id = ?").param(waiting).query(String.class).single()).isEqualTo("CANCELLED");
        UUID order = jdbc.sql("SELECT order_id FROM ticket WHERE id = ?").param(mine.get(0)).query(UUID.class).single();
        await("both refunded", () -> kept(trade) == 0 && kept(order) == PRICE);
        assertThat(payoutStatus(trade)).isEqualTo("PENDING");
        awaitConsistent(CAPACITY);
        awaitInvariants();
    }
}
