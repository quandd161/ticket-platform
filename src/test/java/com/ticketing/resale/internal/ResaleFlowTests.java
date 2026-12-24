package com.ticketing.resale.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;
import com.ticketing.order.OrderApi.PaymentOutcome;

/** Bán lại vé qua HTTP, tiền đi qua cổng giả lập. */
@TestPropertySource(properties = { "ticketing.tickets.issuing=true", "ticketing.tickets.issue-interval=50ms", "ticketing.resale.sweeper-interval=200ms",
        "ticketing.resale.payout-interval=200ms", "ticketing.payment.reconcile-after=2s", "ticketing.payment.job-interval=300ms",
        "ticketing.notification.restock-interval=200ms" })
@SuppressWarnings({ "rawtypes", "unchecked" })
class ResaleFlowTests extends SaleFlowTest {

    private static final long SELLER = 1001;
    private static final long BUYER = 2001;

    @Autowired
    ResaleService resale;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    ApplicationContext context;

    @BeforeEach
    void perfectGateway() {
        gateway(0, 0);
    }

    private void gateway(double failureRate, double dropWebhookRate) {
        http.put().uri("/mock-gateway/config").body(Map.of("latencyMs", 0, "failureRate", failureRate, "duplicateWebhookRate", 0.5,
                "webhookDelayMs", 0, "dropWebhookRate", dropWebhookRate)).retrieve().toBodilessEntity();
    }

    private ResponseEntity<Map> post(String path, long user, Object body) {
        return call(HttpMethod.POST, path, user, UUID.randomUUID().toString(), body);
    }

    private static Map ok(ResponseEntity<Map> res) {
        assertThat(res.getStatusCode().is2xxSuccessful()).as("%s", res.getBody()).isTrue();
        return res.getBody();
    }

    private long zone(String code) {
        return jdbc.sql("SELECT id FROM price_zone WHERE performance_id = ? AND code = ?").params(perf, code).query(Long.class).single();
    }

    /** Vé mua lần đầu, đã có mã QR. */
    private List<UUID> bought(long user, UUID holdId, String voucher) {
        UUID orderId = UUID.fromString((String) ok(post("/api/holds/" + holdId + "/checkout", user, voucher == null ? null : Map.of("voucherCode", voucher)))
                .get("orderId"));
        pay(ok(post("/api/orders/" + orderId + "/payments", user, null)));
        return ticketsOf(orderId, user);
    }

    private List<UUID> ticketsOf(UUID orderId, long user) {
        await("tickets issued", () -> jdbc.sql("SELECT status FROM orders WHERE id = ?").param(orderId).query(String.class).single().equals("TICKET_ISSUED"));
        return ((List<Map>) call(HttpMethod.GET, "/api/orders/" + orderId + "/tickets", user, "unused", null).getBody().get("tickets")).stream()
                .map(t -> UUID.fromString((String) t.get("id"))).toList();
    }

    private UUID ticket(long user) {
        return bought(user, hold(user, 1), null).getFirst();
    }

    private void pay(Map payment) {
        ok(http.post().uri(payment.get("redirectUrl") + "?outcome=SUCCESS").retrieve().toEntity(Map.class));
    }

    private ResponseEntity<Map> list(UUID ticket, long seller, long price) {
        return post("/api/tickets/" + ticket + "/resale", seller, Map.of("price", price));
    }

    private UUID listed(UUID ticket, long seller, long price) {
        return UUID.fromString((String) ok(list(ticket, seller, price)).get("listingId"));
    }

    private ResponseEntity<Map> reserve(UUID listing, long buyer, String key) {
        return call(HttpMethod.POST, "/api/resale/listings/" + listing + "/orders", buyer, key, null);
    }

    private UUID reserved(UUID listing, long buyer) {
        return UUID.fromString((String) ok(reserve(listing, buyer, UUID.randomUUID().toString())).get("orderId"));
    }

    private ResponseEntity<Map> cheapest(long buyer, String key, String zone, long maxPrice) {
        return call(HttpMethod.POST, "/api/performances/" + perf + "/resale/orders", buyer, key, Map.of("priceZoneId", zone(zone), "maxPrice", maxPrice));
    }

    private ResponseEntity<Map> payment(UUID order, long buyer) {
        return post("/api/resale/orders/" + order + "/payments", buyer, null);
    }

    private Map resaleOrder(UUID id, long buyer) {
        return call(HttpMethod.GET, "/api/resale/orders/" + id, buyer, "unused", null).getBody();
    }

    /** @return vé của người mua */
    private UUID purchase(UUID order, long buyer) {
        pay(ok(payment(order, buyer)));
        await("resale order paid", () -> resaleOrder(order, buyer).get("status").equals("PAID"));
        return UUID.fromString((String) resaleOrder(order, buyer).get("ticketId"));
    }

    private String listingStatus(UUID id) {
        return jdbc.sql("SELECT status FROM resale_listing WHERE id = ?").param(id).query(String.class).single();
    }

    private Map ticketView(UUID ticket, long user) {
        return call(HttpMethod.GET, "/api/tickets/" + ticket, user, "unused", null).getBody();
    }

    private String scan(Object qr, boolean admitted) {
        var body = Map.of("performanceId", perf, "device", "gate-1", "scans", List.of(Map.of("scanId", UUID.randomUUID().toString(), "qr", qr,
                "scannedAt", Instant.now().toString(), "admitted", admitted)));
        return (String) ((List<Map>) ok(http.post().uri("/api/gate/check-ins").body(body).retrieve().toEntity(Map.class)).get("results")).getFirst().get("result");
    }

    private List<Map> market(String zone) {
        return (List<Map>) call(HttpMethod.GET, "/api/performances/" + perf + "/resale?priceZoneId=" + zone(zone), BUYER, "unused", null).getBody().get("listings");
    }

    private List<String> mail(long user) {
        return jdbc.sql("SELECT subject FROM notification WHERE user_id = ? ORDER BY id").param(user).query(String.class).list();
    }

    private int quota(long user) {
        return jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM resale_quota WHERE user_id = ? AND performance_id = ?").params(user, perf)
                .query(Integer.class).single();
    }

    private String gatewayStatus(UUID order) {
        return jdbc.sql("SELECT g.status FROM mock_gateway_payment g JOIN payment p ON p.id = g.merchant_ref WHERE p.order_id = ?").param(order)
                .query(String.class).single();
    }

    /** Quá hạn trả tiền: suất diễn đã diễn xong hơn một ngày. */
    private void due(UUID order) {
        jdbc.sql("UPDATE performance SET starts_at = now() - interval '25 hours' WHERE id = ?").param(perf).update();
        jdbc.sql("UPDATE resale_payout SET due_at = now() WHERE order_id = ?").param(order).update();
    }

    private String payoutStatus(UUID order) {
        return jdbc.sql("SELECT status FROM resale_payout WHERE order_id = ?").param(order).query(String.class).single();
    }

    private void awaitInvariants() {
        await("invariants ok", () -> Boolean.TRUE.equals(http.get().uri("/api/admin/invariants/{p}", perf).retrieve().body(Map.class).get("ok")));
    }

    // ---------- đổi chủ ----------

    @Test
    void aSoldTicketChangesHandsExactlyOnce() {
        jdbc.sql("DELETE FROM notification WHERE user_id IN (?, ?)").params(SELLER, BUYER).update();
        long vip = zone("VIP");
        var held = post("/api/performances/" + perf + "/holds", SELLER, Map.of("bestAvailable", Map.of("priceZoneId", vip, "quantity", 2)));
        var seats = bought(SELLER, UUID.fromString((String) ok(held).get("holdId")), null);
        UUID old = seats.getFirst();
        Object oldQr = ticketView(old, SELLER).get("qr");
        Object seat = ticketView(old, SELLER).get("seatId");

        UUID listing = listed(old, SELLER, 3_000_001);
        assertThat(market("GA")).isEmpty();
        assertThat(market("VIP")).singleElement().satisfies(o -> assertThat(o).containsEntry("listingId", listing.toString()).containsEntry("price", 3_000_001)
                .containsEntry("seatId", seat).doesNotContainKeys("sellerId", "ticketId"));
        UUID order = reserved(listing, BUYER);
        assertThat(market("VIP")).isEmpty();
        assertThat(ticketView(old, SELLER)).containsEntry("status", "ISSUED"); // chưa trả tiền thì vé vẫn của người bán
        UUID mine = purchase(order, BUYER);

        assertThat(ticketView(mine, BUYER)).containsEntry("status", "ISSUED").containsEntry("seatId", seat).containsEntry("priceZoneId", (int) vip);
        assertThat(ticketView(old, SELLER)).containsEntry("status", "REISSUED");
        assertThat(call(HttpMethod.GET, "/api/tickets/" + mine, SELLER, "unused", null).getStatusCode().value()).isEqualTo(404);
        assertThat(listingStatus(listing)).isEqualTo("SOLD");
        assertThat(mail(BUYER)).containsExactly("Vé của bạn đã sẵn sàng");
        assertThat(mail(SELLER)).contains("Đã bán được vé Concert");
        awaitInvariants();

        // Ở cổng: mã cũ chết, kể cả với máy quét offline đã tải bundle
        Map bundle = http.get().uri("/api/gate/performances/" + perf + "/bundle").retrieve().body(Map.class);
        assertThat((List) bundle.get("revokedTicketIds")).containsExactly(old.toString());
        assertThat(scan(oldQr, false)).isEqualTo("REVOKED");
        assertThat(scan(ticketView(mine, BUYER).get("qr"), false)).isEqualTo("ACCEPTED");
        assertThat(http.get().uri("/api/admin/performances/" + perf + "/gate-report").retrieve().body(Map.class))
                .containsEntry("issued", 2).containsEntry("reissued", 1).containsEntry("revoked", 0).containsEntry("checkedIn", 1);
        assertThat(http.post().uri("/api/admin/tickets/" + old + "/revoke").retrieve().toEntity(Map.class)).satisfies(r -> assertProblem(r, 409, "ticket-reissued"));

        // Tiền: chưa tới hạn thì chưa trả; tới hạn thì trả giá bán trừ phí 5% (làm tròn phí xuống)
        assertThat(payoutStatus(order)).isEqualTo("PENDING");
        assertThat(jdbc.sql("SELECT due_at FROM resale_payout WHERE order_id = ?").param(order).query(Timestamp.class).single().toInstant())
                .isAfter(Instant.now().plus(Duration.ofHours(47)));
        due(order);
        await("seller paid", () -> payoutStatus(order).equals("PAID"));
        assertThat(jdbc.sql("SELECT user_id || ':' || amount FROM mock_gateway_payout WHERE merchant_ref = ?").param(order).query(String.class).single())
                .isEqualTo(SELLER + ":" + (3_000_001 - 150_000));
        assertThat(mail(SELLER)).contains("Đã chuyển tiền bán vé");
        awaitInvariants();
    }

    /** Trần giá đi theo số tiền thật đã trả, qua mọi lần đổi chủ. */
    @Test
    void nobodySellsForMoreThanTheyPaid() {
        String code = "HALF-" + perf;
        admin("/api/admin/vouchers", Map.of("code", code, "percentOff", 50, "total", 10, "startsAt", Instant.now().minusSeconds(60).toString(),
                "endsAt", Instant.now().plusSeconds(600).toString()));
        UUID discounted = bought(SELLER, hold(SELLER, 2), code).getFirst();
        assertProblem(list(discounted, SELLER, PRICE / 2 + 1), 422, "price-not-allowed");
        assertThat(list(discounted, SELLER, PRICE).getBody()).containsEntry("maxPrice", (int) (PRICE / 2));
        assertProblem(list(discounted, SELLER, 0), 422, "price-not-allowed");
        assertThat(list(discounted, SELLER, PRICE / 2).getStatusCode().value()).isEqualTo(200);

        UUID full = ticket(SELLER);
        assertProblem(list(full, SELLER, PRICE + 1), 422, "price-not-allowed");
        UUID second = purchase(reserved(listed(full, SELLER, 1_000_000), BUYER), BUYER);
        assertProblem(list(second, BUYER, 1_000_001), 422, "price-not-allowed");
        // Vé quay lại chính người bán đầu tiên, chuỗi đổi chủ vẫn đúng
        UUID third = purchase(reserved(listed(second, BUYER, 1_000_000), SELLER), SELLER);
        assertProblem(list(third, SELLER, PRICE), 422, "price-not-allowed");
        assertProblem(list(full, SELLER, 1), 409, "ticket-not-usable");
        awaitInvariants();
    }

    // ---------- tranh nhau ----------

    @Test
    void oneListingHasOneBuyer() throws Exception {
        UUID listing = listed(ticket(SELLER), SELLER, PRICE);
        var winners = new ConcurrentLinkedQueue<Long>();
        var refused = new ConcurrentLinkedQueue<String>();
        concurrently(i -> {
            long buyer = BUYER + i;
            var res = reserve(listing, buyer, "k-" + listing);
            return res.getStatusCode().value() == 201 ? winners.add(buyer) : refused.add((String) res.getBody().get("title"));
        }, 30);
        assertThat(winners).hasSize(1);
        assertThat(refused).hasSize(29).containsOnly("listing-unavailable");
        assertThat(LongStream.range(BUYER, BUYER + 30).map(this::quota).sum()).isEqualTo(1);
        awaitInvariants();
    }

    @Test
    void cheapestGivesEveryBuyerTheirOwnTicket() throws Exception {
        List<UUID> tickets = new ArrayList<>();
        for (int s = 0; s < 3; s++) {
            tickets.addAll(bought(SELLER + s, hold(SELLER + s, 4), null));
        }
        for (int i = 0; i < tickets.size(); i++) {
            listed(tickets.get(i), SELLER + i / 4, 1_000_000 + 10_000 * i);
        }
        var prices = new ConcurrentLinkedQueue<Integer>();
        concurrently(i -> prices.add((Integer) ok(cheapest(BUYER + i, "c-" + perf, "GA", PRICE)).get("price")), 10);
        assertThat(prices).containsExactlyInAnyOrder(IntStream.range(0, 10).mapToObj(i -> 1_000_000 + 10_000 * i).toArray(Integer[]::new));

        assertProblem(cheapest(BUYER + 50, "low", "GA", 1_099_999), 409, "no-listing");
        assertProblem(cheapest(BUYER + 50, "zone", "VIP", VIP_PRICE), 409, "no-listing");
        assertProblem(cheapest(SELLER + 2, "own", "GA", PRICE), 409, "no-listing"); // hai tin còn lại là của chính người này
        assertThat(quota(SELLER + 2)).isZero();
        assertThat(ok(cheapest(BUYER + 50, "ok", "GA", 1_100_000))).containsEntry("price", 1_100_000);
        awaitInvariants();
    }

    @Test
    void repeatingARequestReservesOnce() throws Exception {
        var sold = bought(SELLER, hold(SELLER, 4), null);
        var listings = sold.stream().map(t -> listed(t, SELLER, PRICE)).toList();
        // Lặp nhiều lần: bản trùng tới giữa lúc bản đầu commit là khe rất hẹp
        for (int round = 0; round < 30; round++) {
            String key = "same-" + round;
            Set<Object> ids = ConcurrentHashMap.newKeySet();
            concurrently(i -> ids.add(ok(reserve(listings.getFirst(), BUYER, key)).get("orderId")), 12);
            assertThat(ids).hasSize(1);
            ok(post("/api/resale/orders/" + ids.iterator().next() + "/cancel", BUYER, null));
        }
        Set<Object> ids = ConcurrentHashMap.newKeySet();
        ok(reserve(listings.getFirst(), BUYER, "same"));
        concurrently(i -> ids.add(ok(cheapest(BUYER, "same-cheapest", "GA", PRICE)).get("orderId")), 12);
        assertThat(ids).hasSize(1);
        assertThat(quota(BUYER)).isEqualTo(2);
        assertProblem(reserve(listings.getLast(), BUYER, "same"), 409, "idempotency-key-reused");
        awaitInvariants();
    }

    @Test
    void aBuyerCannotHoardTickets() throws Exception {
        for (long seller = SELLER; seller < SELLER + 2; seller++) {
            for (UUID t : bought(seller, hold(seller, 4), null)) {
                listed(t, seller, PRICE);
            }
        }
        var orders = new ConcurrentLinkedQueue<UUID>();
        var refused = new ConcurrentLinkedQueue<Object>();
        concurrently(i -> {
            var res = cheapest(BUYER, "hoard-" + i, "GA", PRICE);
            return res.getStatusCode().value() == 201 ? orders.add(UUID.fromString((String) res.getBody().get("orderId"))) : refused.add(res.getBody().get("title"));
        }, 8);
        assertThat(orders).hasSize(4);
        assertThat(refused).hasSize(4).containsOnly("limit-exceeded");
        purchase(orders.poll(), BUYER);
        assertProblem(cheapest(BUYER, "more", "GA", PRICE), 422, "limit-exceeded"); // vé đã mua vẫn tính
        UUID cancelled = orders.poll();
        concurrently(i -> ok(post("/api/resale/orders/" + cancelled + "/cancel", BUYER, null)), 5); // chỉ trả quota một lần
        assertThat(quota(BUYER)).isEqualTo(3);
        ok(cheapest(BUYER, "again", "GA", PRICE));
        awaitInvariants();
    }

    /** Người bán đứng ở cổng đúng lúc người mua trả tiền: đúng một người có chỗ, và người mua hụt được hoàn tiền. */
    @Test
    void theSellerWalksInWhileTheBuyerPays() throws Exception {
        int rounds = 12;
        List<UUID> sellersTickets = new ArrayList<>();
        for (int r = 0; r < rounds; r += 4) {
            sellersTickets.addAll(bought(SELLER + r, hold(SELLER + r, 4), null));
        }
        for (int r = 0; r < rounds; r++) {
            long seller = SELLER + r / 4 * 4;
            long buyer = BUYER + r;
            UUID sold = sellersTickets.get(r);
            Object qr = ticketView(sold, seller).get("qr");
            UUID listing = listed(sold, seller, PRICE);
            UUID order = reserved(listing, buyer);
            Map payment = ok(payment(order, buyer));
            boolean[] in = new boolean[1];
            int lead = r % 4;
            concurrently(i -> {
                if (i == 0) {
                    pay(payment);
                } else {
                    sleep(lead * 3L);
                    in[0] = scan(qr, false).equals("ACCEPTED");
                }
                return null;
            }, 2);
            await("order decided", () -> !resaleOrder(order, buyer).get("status").equals("PAYING"));
            assertThat(resaleOrder(order, buyer).get("status")).isEqualTo(in[0] ? "CANCELLED" : "PAID");
            if (in[0]) {
                await("buyer refunded", () -> gatewayStatus(order).equals("REFUNDED"));
                assertThat(listingStatus(listing)).isEqualTo("CANCELLED");
                assertThat(quota(buyer)).isZero();
            }
        }
        awaitInvariants();
    }

    // ---------- hết hạn, huỷ, tiền về muộn ----------

    @Test
    void anUnpaidReservationGoesBackToTheMarket() {
        UUID listing = listed(ticket(SELLER), SELLER, PRICE);
        UUID order = reserved(listing, BUYER);
        assertThat(Instant.parse((String) resaleOrder(order, BUYER).get("expiresAt"))).isBetween(Instant.now().plusSeconds(500), Instant.now().plusSeconds(601));
        expire(order, Duration.ofSeconds(1));
        await("expired", () -> resaleOrder(order, BUYER).get("status").equals("EXPIRED"));
        assertThat(listingStatus(listing)).isEqualTo("ACTIVE");
        assertThat(quota(BUYER)).isZero();
        assertProblem(payment(order, BUYER), 410, "order-expired");
        reserved(listing, BUYER + 1);
        awaitInvariants();
    }

    private void expire(UUID order, Duration ago) {
        jdbc.sql("UPDATE resale_order SET expires_at = ? WHERE id = ?").params(Timestamp.from(Instant.now().minus(ago)), order).update();
    }

    @Test
    void lateMoneyIsAcceptedWithinTheGracePeriodAndRefundedAfterIt() {
        UUID listing = listed(ticket(SELLER), SELLER, PRICE);
        UUID late = reserved(listing, BUYER);
        Map payment = ok(payment(late, BUYER));
        assertProblem(post("/api/resale/orders/" + late + "/cancel", BUYER, null), 409, "payment-in-progress");
        expire(late, Duration.ofSeconds(100));
        sleep(600); // job dọn đã chạy vài lần
        assertThat(resaleOrder(late, BUYER)).containsEntry("status", "PAYING");
        pay(payment);
        await("accepted", () -> resaleOrder(late, BUYER).get("status").equals("PAID"));

        UUID other = listed(ticket(SELLER), SELLER, PRICE);
        UUID tooLate = reserved(other, BUYER);
        Map stale = ok(payment(tooLate, BUYER));
        // Trong một transaction chưa commit thì job dọn chưa thấy: giờ đã quá thì tiền cũng không mua được vé, dù đơn chưa bị đóng
        tx.executeWithoutResult(s -> {
            expire(tooLate, Duration.ofSeconds(121));
            assertThat(resale.paymentSucceeded(tooLate)).isEqualTo(PaymentOutcome.TOO_LATE);
        });
        await("expired", () -> resaleOrder(tooLate, BUYER).get("status").equals("EXPIRED"));
        UUID winner = reserved(other, BUYER + 1);
        pay(stale);
        await("refunded", () -> gatewayStatus(tooLate).equals("REFUNDED"));
        purchase(winner, BUYER + 1);
        awaitInvariants();
    }

    @Test
    void aFailedPaymentCanBeRetriedAndALostWebhookIsFound() {
        UUID order = reserved(listed(ticket(SELLER), SELLER, PRICE), BUYER);
        Map first = ok(payment(order, BUYER));
        ok(http.post().uri(first.get("redirectUrl") + "?outcome=FAIL").retrieve().toEntity(Map.class));
        await("back to reserved", () -> resaleOrder(order, BUYER).get("status").equals("RESERVED"));
        assertThat(payment(order, BUYER + 1).getStatusCode().value()).isEqualTo(404);
        gateway(0, 1);
        purchase(order, BUYER); // không webhook nào tới, chỉ có job đối soát
        assertProblem(payment(order, BUYER), 409, "order-not-payable");
        assertProblem(post("/api/resale/orders/" + order + "/cancel", BUYER, null), 409, "order-not-cancellable");
        awaitInvariants();
    }

    // ---------- tin đăng ----------

    @Test
    void onlyTheOwnerOfAUsableTicketControlsItsListing() {
        UUID mine = ticket(SELLER);
        assertThat(list(mine, BUYER, PRICE).getStatusCode().value()).isEqualTo(404);
        UUID listing = listed(mine, SELLER, PRICE);
        assertThat(listed(mine, SELLER, PRICE)).isEqualTo(listing); // gửi lại
        assertProblem(list(mine, SELLER, PRICE - 1), 409, "already-listed");
        assertProblem(reserve(listing, SELLER, "own"), 409, "own-listing");
        assertThat(withdraw(listing, BUYER)).isEqualTo(404);

        UUID order = reserved(listing, BUYER);
        assertThat(withdraw(listing, SELLER)).isEqualTo(409); // đang có người mua
        ok(post("/api/resale/orders/" + order + "/cancel", BUYER, null));
        assertThat(withdraw(listing, SELLER)).isEqualTo(204);
        assertThat(withdraw(listing, SELLER)).isEqualTo(204);
        assertProblem(reserve(listing, BUYER, "gone"), 409, "listing-unavailable");
        UUID again = listed(mine, SELLER, PRICE - 1);
        assertThat(((List<Map>) call(HttpMethod.GET, "/api/resale/listings/mine", SELLER, "unused", null).getBody().get("listings")))
                .extracting(l -> l.get("listingId")).contains(listing.toString(), again.toString());
        awaitInvariants();
    }

    private int withdraw(UUID listing, long user) {
        return call(HttpMethod.DELETE, "/api/resale/listings/" + listing, user, "unused", null).getStatusCode().value();
    }

    /** Người bán đã vào cửa, tin đăng của họ còn đó: người mua không được dẫn tới một vé chết. */
    @Test
    void deadTicketsLeaveTheMarket() {
        var sold = bought(SELLER, hold(SELLER, 3), null);
        UUID used = listed(sold.get(0), SELLER, 1_000);
        UUID revoked = listed(sold.get(1), SELLER, 2_000);
        UUID good = listed(sold.get(2), SELLER, 3_000);
        assertThat(scan(ticketView(sold.get(0), SELLER).get("qr"), false)).isEqualTo("ACCEPTED");
        http.post().uri("/api/admin/tickets/" + sold.get(1) + "/revoke").retrieve().toBodilessEntity();
        assertProblem(reserve(used, BUYER, "dead"), 409, "listing-unavailable");
        assertThat(ok(cheapest(BUYER, "live", "GA", PRICE))).containsEntry("listingId", good.toString());
        assertThat(List.of(listingStatus(used), listingStatus(revoked))).containsOnly("CANCELLED");
        assertProblem(list(sold.get(0), SELLER, 1_000), 409, "ticket-not-usable");
        assertThat(quota(BUYER)).isEqualTo(1);
        awaitInvariants();
    }

    /** Chợ đóng trước giờ diễn, để máy quét offline kịp biết mọi mã đã chết. */
    @Test
    void theMarketClosesBeforeTheShow() {
        var sold = bought(SELLER, hold(SELLER, 2), null);
        startsIn(Duration.ofMinutes(125));
        UUID listing = listed(sold.get(0), SELLER, PRICE);
        UUID order = reserved(listing, BUYER);
        Instant closes = Instant.now().plus(Duration.ofMinutes(5));
        assertThat(Instant.parse((String) resaleOrder(order, BUYER).get("expiresAt"))).isBetween(closes.minusSeconds(20), closes); // không phải 10 phút
        ok(post("/api/resale/orders/" + order + "/cancel", BUYER, null));

        jdbc.sql("UPDATE resale_listing SET closes_at = now() WHERE id = ?").param(listing).update();
        assertThat(market("GA")).isEmpty();
        assertProblem(reserve(listing, BUYER, "late"), 409, "listing-unavailable");
        assertProblem(cheapest(BUYER, "late-cheapest", "GA", PRICE), 409, "no-listing");
        startsIn(Duration.ofMinutes(119));
        assertProblem(list(sold.get(1), SELLER, PRICE), 409, "resale-closed");
        awaitInvariants();
    }

    private void startsIn(Duration d) {
        jdbc.sql("UPDATE performance SET starts_at = ? WHERE id = ?").params(Timestamp.from(Instant.now().plus(d)), perf).update();
    }

    // ---------- trả tiền người bán ----------

    @Test
    void aSellerWhoUsedTheOldCodeIsNotPaidUntilSomeoneDecides() {
        UUID sold = ticket(SELLER);
        Object qr = ticketView(sold, SELLER).get("qr");
        UUID order = reserved(listed(sold, SELLER, PRICE), BUYER);
        purchase(order, BUYER);
        String approve = "/api/admin/resale/payouts/" + order + "/approve";
        assertProblem(post(approve, 0, null), 409, "payout-not-withheld");
        assertThat(scan(qr, true)).isEqualTo("REVOKED"); // máy quét offline đã cho vào
        due(order);
        await("withheld", () -> payoutStatus(order).equals("WITHHELD"));
        assertThat(jdbc.sql("SELECT count(*) FROM mock_gateway_payout WHERE merchant_ref = ?").param(order).query(Long.class).single()).isZero();
        Map report = http.get().uri("/api/admin/performances/" + perf + "/resale-report").retrieve().body(Map.class);
        assertThat(report).containsEntry("sold", 1).containsEntry("soldAmount", (int) PRICE);
        assertThat((List<Map>) report.get("withheldPayouts")).singleElement().satisfies(p -> assertThat(p).containsEntry("orderId", order.toString()));
        assertThat(post(approve, 0, null).getStatusCode().value()).isEqualTo(204);
        await("paid", () -> payoutStatus(order).equals("PAID"));
        assertThat(post(approve, 0, null).getStatusCode().value()).isEqualTo(204);
        awaitInvariants();
    }

    /** Cổng lỗi một nửa số lần, có lúc lỗi sau khi đã chuyển tiền: mỗi người bán vẫn nhận đúng một lần. */
    @Test
    void sellersArePaidOnceEvenWhenTheGatewayFails() {
        List<UUID> orders = new ArrayList<>();
        for (UUID t : bought(SELLER, hold(SELLER, 4), null)) {
            UUID order = reserved(listed(t, SELLER, PRICE), BUYER);
            purchase(order, BUYER);
            orders.add(order);
        }
        gateway(0.6, 0);
        orders.forEach(this::due);
        await("all paid", () -> orders.stream().allMatch(o -> payoutStatus(o).equals("PAID")));
        assertThat(jdbc.sql("SELECT merchant_ref FROM mock_gateway_payout WHERE user_id = ? AND amount = ?").params(SELLER, PRICE * 95 / 100)
                .query(UUID.class).list()).containsAll(orders);
        assertThat(new HashSet<>(mail(SELLER))).contains("Đã chuyển tiền bán vé");
    }

    // ---------- báo có vé, invariant ----------

    @Test
    void peopleWaitingForTicketsHearAboutResaleEvenAfterTheSaleEnded() {
        long fan = 9_000_000 + perf;
        UUID sold = ticket(SELLER);
        jdbc.sql("UPDATE sale_phase SET ends_at = now() - interval '1 second' WHERE performance_id = ?").param(perf).update();
        call(HttpMethod.PUT, "/api/performances/" + perf + "/restock-watch", fan, "unused", null);
        sleep(700);
        assertThat(mail(fan)).isEmpty();
        listed(sold, SELLER, PRICE);
        await("told", () -> mail(fan).equals(List.of("Vừa có vé: Concert")));

        call(HttpMethod.PUT, "/api/performances/" + perf + "/restock-watch", fan + 1, "unused", null);
        startsIn(Duration.ofSeconds(-1));
        await("nothing to wait for", () -> jdbc.sql("SELECT count(*) FROM restock_watch WHERE performance_id = ?").param(perf).query(Long.class).single() == 0);
    }

    private long resaleMismatches() {
        Object report = ReflectionTestUtils.invokeMethod(context.getBean("invariantController"), "check", perf);
        return (long) ReflectionTestUtils.invokeMethod(report, "resaleMismatches");
    }

    /** Phép kiểm tra phải bắt được lỗi, không chỉ luôn trả về 0. */
    @Test
    void theInvariantCheckNoticesEveryKindOfDamage() {
        var sold = bought(SELLER, hold(SELLER, 3), null);
        UUID paid = reserved(listed(sold.get(0), SELLER, PRICE), BUYER);
        UUID mine = purchase(paid, BUYER);
        UUID open = listed(sold.get(1), SELLER, PRICE);
        reserved(open, BUYER);
        UUID listing = jdbc.sql("SELECT listing_id FROM resale_order WHERE id = ?").param(paid).query(UUID.class).single();
        awaitInvariants();
        for (String damage : List.of(
                "UPDATE resale_listing SET status = 'ACTIVE' WHERE id = '" + listing + "'",
                "UPDATE resale_listing SET status = 'CANCELLED' WHERE id = '" + open + "'",
                "UPDATE resale_order SET status = 'EXPIRED' WHERE listing_id = '" + open + "'",
                "UPDATE ticket SET user_id = 5 WHERE id = '" + mine + "'",
                "UPDATE ticket SET status = 'ISSUED', serial = 9 WHERE id = '" + sold.get(0) + "'",
                "UPDATE ticket SET status = 'REISSUED' WHERE id = '" + sold.get(2) + "'",
                "UPDATE payment SET status = 'REFUNDED' WHERE order_id = '" + paid + "'",
                "UPDATE payment SET amount = 1 WHERE order_id = '" + paid + "'",
                "DELETE FROM resale_payout WHERE order_id = '" + paid + "'",
                "UPDATE resale_quota SET quantity = 1 WHERE performance_id = " + perf)) {
            tx.executeWithoutResult(s -> {
                jdbc.sql(damage).update();
                assertThat(resaleMismatches()).as(damage).isPositive();
                s.setRollbackOnly();
            });
        }
        awaitInvariants();
    }
}
