package com.ticketing.transfer.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;

/** Tặng vé qua HTTP (ADR-0028). */
@TestPropertySource(properties = { "ticketing.tickets.issuing=true", "ticketing.tickets.issue-interval=50ms", "ticketing.changes.interval=100ms",
        "ticketing.changes.settle-after=300ms", "ticketing.changes.recheck=100ms", "ticketing.payment.job-interval=300ms", "ticketing.payment.reconcile-after=2s" })
@SuppressWarnings({ "rawtypes", "unchecked" })
class TransferFlowTests extends SaleFlowTest {

    private static final long ALICE = 5001;
    private static final long BOB = 5002;
    private static final long CAROL = 5003;

    @Autowired
    TransactionTemplate tx;
    @Autowired
    @Qualifier("invariantController")
    Object invariants;

    @BeforeEach
    void perfectGateway() {
        http.put().uri("/mock-gateway/config").body(Map.of("latencyMs", 0, "failureRate", 0, "duplicateWebhookRate", 0, "webhookDelayMs", 0,
                "dropWebhookRate", 0)).retrieve().toBodilessEntity();
        jdbc.sql("DELETE FROM notification").update();
    }

    private ResponseEntity<Map> post(String path, long user, Object body) {
        return call(HttpMethod.POST, path, user, UUID.randomUUID().toString(), body);
    }

    private static Map ok(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().is2xxSuccessful()).as("%s", res.getBody()).isTrue();
        return res.getBody();
    }

    private static UUID uuid(Object id) {
        return UUID.fromString((String) id);
    }

    private void pay(Map payment) {
        ok(http.post().uri(payment.get("redirectUrl") + "?outcome=SUCCESS").retrieve().toEntity(Map.class));
    }

    private UUID bought(long user) {
        UUID order = order(hold(user, 1), user);
        pay(ok(post("/api/orders/" + order + "/payments", user, null)));
        await("ticket issued", () -> !((List) call(HttpMethod.GET, "/api/orders/" + order + "/tickets", user, "-", null).getBody().get("tickets")).isEmpty());
        return uuid(((List<Map>) call(HttpMethod.GET, "/api/orders/" + order + "/tickets", user, "-", null).getBody().get("tickets")).getFirst().get("id"));
    }

    private ResponseEntity<Map> list(UUID ticket, long seller, long price) {
        return post("/api/tickets/" + ticket + "/resale", seller, Map.of("price", price));
    }

    private UUID resold(UUID ticket, long seller, long buyer, long price) {
        UUID order = uuid(ok(post("/api/resale/listings/" + ok(list(ticket, seller, price)).get("listingId") + "/orders", buyer, null)).get("orderId"));
        pay(ok(post("/api/resale/orders/" + order + "/payments", buyer, null)));
        await("resold", () -> call(HttpMethod.GET, "/api/resale/orders/" + order, buyer, "-", null).getBody().get("status").equals("PAID"));
        return uuid(call(HttpMethod.GET, "/api/resale/orders/" + order, buyer, "-", null).getBody().get("ticketId"));
    }

    private static String email(long user) {
        return "User-" + user + "@dev.invalid";
    }

    private ResponseEntity<Map> offer(UUID ticket, long from, long to) {
        return post("/api/tickets/" + ticket + "/transfer", from, Map.of("email", email(to)));
    }

    private ResponseEntity<Map> accept(Object transfer, long user) {
        return post("/api/transfers/" + transfer + "/accept", user, null);
    }

    private UUID given(UUID ticket, long from, long to) {
        return uuid(ok(accept(ok(offer(ticket, from, to)).get("id"), to)).get("ticketId"));
    }

    private Map view(UUID ticket, long user) {
        return call(HttpMethod.GET, "/api/tickets/" + ticket, user, "-", null).getBody();
    }

    private String scan(Object qr) {
        var body = Map.of("performanceId", perf, "device", "gate-1", "scans", List.of(Map.of("scanId", UUID.randomUUID().toString(), "qr", qr,
                "scannedAt", Instant.now().toString(), "admitted", false)));
        return (String) ((List<Map>) ok(http.post().uri("/api/gate/check-ins").body(body).retrieve().toEntity(Map.class)).get("results")).getFirst().get("result");
    }

    private List<Map> transfers(long user) {
        return (List<Map>) call(HttpMethod.GET, "/api/transfers", user, "-", null).getBody().get("transfers");
    }

    private long mail(long user, String subject) {
        return jdbc.sql("SELECT count(*) FROM notification WHERE user_id = ? AND subject LIKE ?").params(user, subject + "%").query(Long.class).single();
    }

    private void returnsOpen(int feePercent) {
        ok(call(HttpMethod.PUT, "/api/admin/performances/" + perf + "/refund-window", 99, "-",
                Map.of("closesAt", Instant.now().plusSeconds(3_600).toString(), "feePercent", feePercent)));
    }

    private Map report() {
        return http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class);
    }

    private void awaitInvariants() {
        await("invariants ok", () -> Boolean.TRUE.equals(report().get("ok")));
    }

    @Test
    void theTicketMovesOnlyWhenTheOtherPersonAccepts() {
        UUID old = bought(ALICE);
        Object oldQr = view(old, ALICE).get("qr");
        Map offered = ok(offer(old, ALICE, BOB));
        assertThat(offered).containsEntry("incoming", false).containsEntry("other", email(BOB).toLowerCase()).containsEntry("status", "PENDING");
        assertThat(ok(offer(old, ALICE, BOB))).as("bấm lại").containsEntry("id", offered.get("id"));
        assertProblem(offer(old, ALICE, CAROL), 409, "already-offered");
        assertThat(view(old, ALICE)).containsEntry("status", "ISSUED");
        assertThat(transfers(BOB)).singleElement().satisfies(t -> assertThat(t).containsEntry("incoming", true).containsEntry("other", email(ALICE).toLowerCase())
                .containsEntry("ticketId", null));
        assertThat(mail(BOB, "Bạn được tặng vé")).isEqualTo(1);
        assertProblem(accept(offered.get("id"), CAROL), 404, "not-found");
        assertProblem(accept(offered.get("id"), ALICE), 404, "not-found");

        UUID fresh = uuid(ok(accept(offered.get("id"), BOB)).get("ticketId"));
        assertThat(ok(accept(offered.get("id"), BOB))).as("nhận lại").containsEntry("ticketId", fresh.toString());
        assertThat(view(old, ALICE)).containsEntry("status", "REISSUED");
        assertProblem(call(HttpMethod.GET, "/api/tickets/" + fresh, ALICE, "-", null), 404, "not-found");
        assertThat((List<Map>) call(HttpMethod.GET, "/api/tickets/mine", BOB, "-", null).getBody().get("tickets"))
                .anySatisfy(t -> assertThat(t).containsEntry("id", fresh.toString()).containsEntry("gifted", true).doesNotContainKey("qr"));
        assertThat((List<Map>) call(HttpMethod.GET, "/api/tickets/mine", ALICE, "-", null).getBody().get("tickets")).extracting(t -> t.get("id"))
                .doesNotContain(old.toString());
        assertThat(scan(oldQr)).isEqualTo("REVOKED");
        assertThat(scan(view(fresh, BOB).get("qr"))).isEqualTo("ACCEPTED");
        assertThat(mail(BOB, "Vé của bạn đã sẵn sàng")).isEqualTo(1);
        assertThat(mail(ALICE, "Vé đã được nhận")).isEqualTo(1);
        assertProblem(call(HttpMethod.DELETE, "/api/transfers/" + offered.get("id"), ALICE, "-", null), 409, "transfer-accepted");
        awaitInvariants();
    }

    @Test
    void offersCanBeDeclinedOrWithdrawn() {
        UUID ticket = bought(ALICE);
        Object first = ok(offer(ticket, ALICE, BOB)).get("id");
        assertProblem(post("/api/transfers/" + first + "/decline", ALICE, null), 404, "not-found");
        for (int i = 0; i < 2; i++) {
            assertThat(post("/api/transfers/" + first + "/decline", BOB, null).getStatusCode().value()).isEqualTo(204);
        }
        assertProblem(accept(first, BOB), 409, "transfer-declined");
        Object second = ok(offer(ticket, ALICE, CAROL)).get("id");
        assertThat(call(HttpMethod.DELETE, "/api/transfers/" + second, ALICE, "-", null).getStatusCode().value()).isEqualTo(204);
        assertProblem(accept(second, CAROL), 409, "transfer-withdrawn");
        assertThat(view(ticket, ALICE)).containsEntry("status", "ISSUED");
    }

    @Test
    void refusesWhatCannotWork() {
        UUID ticket = bought(ALICE);
        String path = "/api/tickets/" + ticket + "/transfer";
        assertProblem(post(path, ALICE, Map.of("email", "nobody@example.com")), 422, "recipient-not-found");
        assertProblem(post(path, ALICE, Map.of("email", " ")), 400, "invalid-request");
        assertProblem(offer(ticket, ALICE, ALICE), 400, "invalid-request");
        assertProblem(offer(ticket, BOB, CAROL), 404, "not-found");
        Object offer = ok(offer(ticket, ALICE, BOB)).get("id");
        jdbc.sql("UPDATE performance SET starts_at = now() + interval '1 hour' WHERE id = ?").param(perf).update();
        assertProblem(accept(offer, BOB), 409, "transfer-closed");
        assertProblem(offer(ticket, ALICE, CAROL), 409, "transfer-closed");
    }

    /** Không thì tặng vé là đường vòng qua trần giá, qua giới hạn mỗi người, và là cách rút tiền của người khác. */
    @Test
    void aGiftCanOnlyGoBackToThePersonWhoPaid() {
        returnsOpen(0);
        UUID gift = given(bought(ALICE), ALICE, BOB);
        assertProblem(list(gift, BOB, 1), 409, "gifted-ticket");
        assertProblem(offer(gift, BOB, CAROL), 409, "gifted-ticket");
        assertProblem(post("/api/tickets/" + gift + "/refund", BOB, null), 409, "gifted-ticket");
        awaitInvariants();

        UUID back = given(gift, BOB, ALICE);
        UUID again = given(back, ALICE, CAROL); // người đã trả tiền có đủ quyền như cũ
        UUID home = given(again, CAROL, ALICE);
        assertProblem(list(home, ALICE, PRICE + 1), 422, "price-not-allowed");
        UUID sold = resold(home, ALICE, BOB, PRICE);
        assertThat(ok(list(sold, BOB, PRICE))).containsEntry("status", "ACTIVE");
        awaitInvariants();
    }

    /** Vé mua lại giá thấp, tặng đi rồi nhận về: hoàn đúng số tiền của lần mua lại, vào đúng đơn đó, không phải giá gốc của người bán đầu tiên. */
    @Test
    void theRefundFollowsTheMoneyNotTheTicketId() {
        returnsOpen(0);
        UUID cheap = resold(bought(ALICE), ALICE, BOB, PRICE / 2);
        UUID home = given(given(cheap, BOB, CAROL), CAROL, BOB);
        assertProblem(list(home, BOB, PRICE), 422, "price-not-allowed");
        assertThat(ok(post("/api/tickets/" + home + "/refund", BOB, null))).containsEntry("amount", (int) (PRICE / 2));
        assertThat(jdbc.sql("SELECT p.kind FROM refund r JOIN payment p ON p.id = r.payment_id WHERE r.id = ?").param(home).query(String.class).single())
                .isEqualTo("RESALE");
        awaitInvariants();
    }

    @Test
    void acceptingClosesTheListingButNeverTakesATicketSomeoneIsPayingFor() {
        UUID listed = bought(ALICE);
        Object listing = ok(list(listed, ALICE, PRICE)).get("listingId");
        given(listed, ALICE, BOB);
        assertProblem(post("/api/resale/listings/" + listing + "/orders", CAROL, null), 409, "listing-unavailable");

        UUID wanted = bought(ALICE);
        Object offer = ok(offer(wanted, ALICE, BOB)).get("id");
        Object order = ok(post("/api/resale/listings/" + ok(list(wanted, ALICE, PRICE)).get("listingId") + "/orders", CAROL, null)).get("orderId");
        assertProblem(accept(offer, BOB), 409, "ticket-being-sold");
        assertThat(view(wanted, ALICE)).containsEntry("status", "ISSUED");
        pay(ok(post("/api/resale/orders/" + order + "/payments", CAROL, null)));
        await("sold", () -> view(wanted, ALICE).get("status").equals("REISSUED"));
        assertProblem(accept(offer, BOB), 409, "ticket-not-usable");
        assertProblem(accept(offer, BOB), 409, "transfer-withdrawn");
        awaitInvariants();
    }

    /** Nhận vé, bán vé, vào cửa, rút lời mời cùng lúc: đúng một việc thành công với vé đó. */
    @Test
    void oneTicketHasOneFate() throws Exception {
        for (int round = 0; round < 8; round++) {
            long giver = 5100 + round;
            long friend = 5200 + round;
            UUID ticket = bought(giver);
            Object qr = view(ticket, giver).get("qr");
            Object offer = ok(offer(ticket, giver, friend)).get("id");
            concurrently(i -> switch (i % 3) {
                case 0 -> accept(offer, friend);
                case 1 -> scan(qr);
                default -> list(ticket, giver, PRICE);
            }, 9);
            String fate = (String) view(ticket, giver).get("status");
            long accepted = jdbc.sql("SELECT count(*) FROM ticket_transfer WHERE ticket_id = ? AND status = 'ACCEPTED'").param(ticket).query(Long.class).single();
            assertThat(fate).isEqualTo(accepted == 1 ? "REISSUED" : "CHECKED_IN");
            assertThat(jdbc.sql("SELECT count(*) FROM ticket WHERE replaces = ?").param(ticket).query(Long.class).single()).isEqualTo(accepted);
        }
        assertThat(report()).containsEntry("transferMismatches", 0).containsEntry("resaleMismatches", 0);
    }

    /** Người được tặng không có đơn nào, nên không nhận được thư hoàn tiền; họ vẫn phải biết là đừng tới. */
    @Test
    void cancellingTheShowPaysTheBuyerAndTellsTheHolder() {
        UUID gift = given(bought(ALICE), ALICE, BOB);
        ok(post("/api/admin/performances/" + perf + "/cancel", 99, Map.of("reason", "Bão số 9")));
        await("both know", () -> mail(ALICE, "Suất diễn bị huỷ") == 1 && mail(BOB, "Suất diễn bị huỷ") == 1);
        assertThat(view(gift, BOB)).containsEntry("status", "VOID");
        assertThat(jdbc.sql("SELECT count(*) FROM refund WHERE user_id = ? AND reason = 'performance-cancelled'").param(BOB).query(Long.class).single()).isZero();
        awaitInvariants();
    }

    @Test
    void theInvariantCheckNoticesDamage() {
        UUID gift = given(bought(ALICE), ALICE, BOB);
        awaitInvariants();
        for (String damage : List.of(
                "UPDATE ticket SET gift_from = NULL WHERE id = :t",
                "UPDATE ticket SET gift_from = 77 WHERE id = :t",
                "UPDATE ticket SET paid_as = :t WHERE id = :t",
                "UPDATE ticket SET user_id = 77 WHERE id = :t",
                "UPDATE ticket SET replaces = NULL WHERE id = :t",
                "DELETE FROM ticket_transfer WHERE new_ticket_id = :t",
                """
                INSERT INTO resale_listing (id, ticket_id, seller_id, performance_id, price_zone_id, price, currency, closes_at)
                SELECT gen_random_uuid(), id, user_id, performance_id, price_zone_id, 1, 'VND', now() FROM ticket WHERE id = :t""")) {
            tx.executeWithoutResult(status -> {
                assertThat(jdbc.sql(damage).param("t", gift).update()).as(damage).isEqualTo(1);
                assertThat(ReflectionTestUtils.<Long>invokeMethod(org.springframework.test.util.ReflectionTestUtils
                        .<Object>invokeMethod(invariants, "check", perf), "transferMismatches")).as(damage).isPositive();
                status.setRollbackOnly();
            });
        }
    }
}
