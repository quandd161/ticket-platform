package com.ticketing.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFlowTest;
import com.ticketing.payment.internal.GatewayClient.StatementType;

/** Đối chiếu với sao kê của cổng giả lập (ADR-0025). Job đối soát và hoàn tiền tắt, để thấy riêng việc của phần này. */
@TestPropertySource(properties = "ticketing.payment.job-interval=1h")
@SuppressWarnings({ "unchecked", "rawtypes" })
class StatementCheckTests extends SaleFlowTest {

    private static final long ADMIN = 99;

    @Autowired
    StatementCheck statement;
    @Autowired
    PaymentService payments;
    @Autowired
    TransactionTemplate tx;
    @MockitoSpyBean
    GatewayClient gatewayClient;

    private Instant started;

    @BeforeEach
    void reliableGateway() {
        gateway(0, 0);
        started = Instant.now().minusSeconds(5);
    }

    private void gateway(double failureRate, double dropWebhookRate) {
        http.put().uri("/mock-gateway/config").body(Map.of("latencyMs", 0, "failureRate", failureRate, "duplicateWebhookRate", 0, "webhookDelayMs", 0,
                "dropWebhookRate", dropWebhookRate)).retrieve().toBodilessEntity();
    }

    private ResponseEntity<Map> post(String path, Object body) {
        return call(HttpMethod.POST, path, ADMIN, "unused", body);
    }

    private Map check(Instant from, Instant to) {
        var res = post("/api/admin/statement-checks", Map.of("from", from.toString(), "to", to.toString()));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
        assertThat(res.getBody()).containsEntry("status", "DONE").containsEntry("unverified", 0);
        return res.getBody();
    }

    private Map check() {
        return check(started, Instant.now().plusSeconds(5));
    }

    /** Khoản lệch đang mở, hoặc null. */
    private Map issue(UUID reference) {
        return issues(true, reference);
    }

    private Map issues(boolean open, UUID reference) {
        List<Map> all = (List<Map>) call(HttpMethod.GET, "/api/admin/payment-issues?limit=500&open=" + open, ADMIN, "unused", null).getBody().get("issues");
        return all.stream().filter(i -> i.get("reference").equals(reference.toString())).findFirst().orElse(null);
    }

    private Map refund(UUID... references) {
        var res = post("/api/admin/payment-issues/refund", Map.of("references", List.of(references)));
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private static Map failure(UUID ref, String reason) {
        return Map.of("reference", ref.toString(), "reason", reason);
    }

    private String gatewayStatus(UUID payment) {
        return jdbc.sql("SELECT status FROM mock_gateway_payment WHERE merchant_ref = ?").param(payment).query(String.class).single();
    }

    private String paymentStatus(UUID payment) {
        return jdbc.sql("SELECT status FROM payment WHERE id = ?").param(payment).query(String.class).single();
    }

    private void set(String table, String key, UUID id, String assignment) {
        assertThat(jdbc.sql("UPDATE %s SET %s WHERE %s = ?".formatted(table, assignment, key)).param(id).update()).isEqualTo(1);
    }

    private Map open(UUID orderId) {
        var res = call(HttpMethod.POST, "/api/orders/" + orderId + "/payments", USER, "unused", null);
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    private UUID pay(UUID orderId) {
        Map payment = open(orderId);
        assertThat(http.post().uri(payment.get("redirectUrl") + "?outcome=SUCCESS").retrieve().toBodilessEntity().getStatusCode().value()).isEqualTo(200);
        return UUID.fromString((String) payment.get("paymentId"));
    }

    private UUID paid() {
        UUID orderId = order(hold(USER, 1), USER);
        UUID payment = pay(orderId);
        await("order paid", () -> orderStatus(orderId).equals("PAID"));
        return payment;
    }

    /** Vùng cũ chết mang theo đơn: ở đây không còn gì, còn cổng vẫn giữ tiền. */
    @Test
    void moneyNobodyRemembersIsFoundAndReturned() {
        UUID payment = paid();
        UUID kept = paid();
        jdbc.sql("DELETE FROM payment WHERE id = ?").param(payment).update();

        assertThat(refund(payment)).containsEntry("failed", List.of(failure(payment, "issue-not-found")));
        assertThat((Integer) check().get("issues")).isPositive();
        assertThat(issue(payment)).containsEntry("kind", "UNKNOWN").containsEntry("gatewayAmount", (int) PRICE).containsEntry("gatewayStatus", "SUCCEEDED")
                .containsEntry("ourStatus", null).containsEntry("direction", "IN");
        assertThat(issue(kept)).isNull();
        assertThat(gatewayStatus(payment)).as("chỉ báo, không tự hoàn").isEqualTo("SUCCEEDED");
        String foundAt = (String) issue(payment).get("foundAt");
        check();
        assertThat(issue(payment)).as("gặp lại thì vẫn là khoản cũ").containsEntry("foundAt", foundAt);

        for (int i = 0; i < 2; i++) { // bấm hai lần
            assertThat(refund(payment)).containsEntry("refunded", List.of(payment.toString())).containsEntry("failed", List.of());
        }
        assertThat(gatewayStatus(payment)).isEqualTo("REFUNDED");
        assertThat(gatewayStatus(kept)).isEqualTo("SUCCEEDED");
        check();
        assertThat(issue(payment)).isNull();
        assertThat(issues(false, payment)).containsEntry("resolution", "REFUNDED").containsEntry("resolvedBy", (int) ADMIN);
    }

    /** Đối soát từng hỏi cổng lúc cổng chưa có giao dịch nên ghi FAILED; khách trả tiền sau đó mà webhook mất. Không ai hỏi lại nữa. */
    @Test
    void moneyWithoutAWebhookIsAppliedLate() {
        gateway(0, 1);
        UUID orderId = order(hold(USER, 1), USER);
        UUID forgotten = pay(orderId);
        set("payment", "id", forgotten, "status = 'FAILED'");
        UUID other = order(hold(USER, 1), USER);
        UUID waiting = pay(other);

        assertThat((Integer) check().get("applied")).isGreaterThanOrEqualTo(2);
        assertThat(paymentStatus(forgotten)).isEqualTo("SUCCEEDED");
        assertThat(paymentStatus(waiting)).isEqualTo("SUCCEEDED");
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        assertThat(issue(forgotten)).isNull();
        assertThat(check()).containsEntry("applied", 0);
        awaitConsistent(CAPACITY - 2);
    }

    @Test
    void everyKindOfMismatchIsReportedAndClosesWhenItIsGone() {
        UUID missing = paid();
        UUID returned = paid();
        UUID wrongAmount = paid();
        UUID notRefunded = paid();
        set("mock_gateway_payment", "merchant_ref", missing, "status = 'FAILED'");
        set("mock_gateway_payment", "merchant_ref", returned, "status = 'REFUNDED', refunded_amount = amount");
        set("mock_gateway_payment", "merchant_ref", wrongAmount, "amount = amount - 1");
        set("payment", "id", notRefunded, "status = 'REFUNDED'");
        check();
        assertThat(issue(missing)).containsEntry("kind", "MISSING_AT_GATEWAY").containsEntry("ourStatus", "SUCCEEDED").containsEntry("gatewayStatus", "FAILED");
        assertThat(issue(returned)).containsEntry("kind", "REFUNDED_BUT_KEPT");
        assertThat(issue(wrongAmount)).containsEntry("kind", "AMOUNT_MISMATCH").containsEntry("ourAmount", (int) PRICE).containsEntry("gatewayAmount", (int) PRICE - 1);
        assertThat(issue(notRefunded)).containsEntry("kind", "REFUND_NOT_DONE");
        assertThat(issue(notRefunded).get("orderId")).isNotNull();

        assertThat((List<Map>) refund(missing, returned, wrongAmount, notRefunded).get("failed")).containsExactlyInAnyOrder(
                failure(missing, "not-refundable"), failure(returned, "not-refundable"), failure(wrongAmount, "not-refundable"));
        assertThat(gatewayStatus(notRefunded)).isEqualTo("REFUNDED");
        assertThat(gatewayStatus(wrongAmount)).isEqualTo("SUCCEEDED");

        for (UUID id : List.of(missing, returned)) {
            set("mock_gateway_payment", "merchant_ref", id, "status = 'SUCCEEDED', refunded_amount = 0");
        }
        set("mock_gateway_payment", "merchant_ref", wrongAmount, "amount = amount + 1");
        check(Instant.now().plusSeconds(60), Instant.now().plusSeconds(61)); // khoản đang mở được hỏi lại dù nằm ngoài khoảng thời gian
        for (UUID id : List.of(missing, returned, wrongAmount)) {
            assertThat(issue(id)).isNull();
            assertThat(issues(false, id)).containsEntry("resolution", "GONE");
        }
        set("mock_gateway_payment", "merchant_ref", missing, "status = 'REFUNDED', refunded_amount = amount");
        check();
        assertThat(issue(missing)).as("lệch lại thì mở lại").containsEntry("kind", "REFUNDED_BUT_KEPT").containsEntry("resolution", null);
        set("mock_gateway_payment", "merchant_ref", missing, "status = 'SUCCEEDED', refunded_amount = 0");
        check();
    }

    /** Hoàn từng phần (ADR-0026): lệnh chưa gửi là bình thường, kẹt quá lâu hay cổng làm mất là lệch, và duyệt thì gửi lại đúng các lệnh đã ghi. */
    @Test
    void partialRefundsAreComparedByAmount() {
        UUID payment = paid();
        UUID orderId = jdbc.sql("SELECT order_id FROM payment WHERE id = ?").param(payment).query(UUID.class).single();
        UUID first = UUID.randomUUID();
        tx.executeWithoutResult(s -> payments.refundPart(first, orderId, USER, 500_000, "ticket-returned"));
        check();
        assertThat(issue(payment)).as("vừa ghi, job chưa gửi").isNull();
        set("payment", "id", payment, "updated_at = now() - interval '2 hours'");
        check();
        assertThat(issue(payment)).containsEntry("kind", "REFUND_NOT_DONE").containsEntry("ourRefunded", 0).containsEntry("gatewayRefunded", 0);
        assertThat(refund(payment)).containsEntry("refunded", List.of(payment.toString()));
        assertThat(refunded(payment)).isEqualTo(500_000);
        payments.sendRefunds(); // job sống lại, gửi cùng lệnh đó
        assertThat(refunded(payment)).isEqualTo(500_000);
        assertThat(payments.refundSent(first)).isTrue();
        check();
        assertThat(issue(payment)).isNull();

        set("mock_gateway_payment", "merchant_ref", payment, "refunded_amount = 499999");
        check();
        assertThat(issue(payment)).containsEntry("kind", "REFUND_NOT_DONE").containsEntry("ourRefunded", 500_000).containsEntry("gatewayRefunded", 499_999);
        set("mock_gateway_payment", "merchant_ref", payment, "refunded_amount = 500001");
        check();
        assertThat(issue(payment)).containsEntry("kind", "REFUNDED_BUT_KEPT");
        set("mock_gateway_payment", "merchant_ref", payment, "refunded_amount = 500000");
        check();
        assertThat(issue(payment)).isNull();
    }

    private long refunded(UUID payment) {
        return jdbc.sql("SELECT refunded_amount FROM mock_gateway_payment WHERE merchant_ref = ?").param(payment).query(Long.class).single();
    }

    /** Người trực duyệt theo một bản báo cáo cũ; từ lúc đó tới giờ sổ đã đổi. */
    @Test
    void refundLooksAgainBeforeItMovesMoney() {
        UUID payment = paid();
        set("payment", "id", payment, "status = 'REFUNDED'");
        check();
        set("payment", "id", payment, "status = 'SUCCEEDED'");
        assertThat(refund(payment)).containsEntry("failed", List.of(failure(payment, "issue-changed")));
        assertThat(gatewayStatus(payment)).isEqualTo("SUCCEEDED");
        check();
        assertThat(refund(payment)).containsEntry("failed", List.of(failure(payment, "not-refundable")));
    }

    /** Đơn được hoàn xong đúng lúc đang xem nó: giữa lúc đọc sổ và lúc cổng trả lời, hoặc ngay sau khi cổng trả lời. */
    @Test
    void aRefundWhileLookingIsNotAnIssue() {
        for (boolean before : List.of(true, false)) {
            UUID payment = paid();
            jdbc.sql("INSERT INTO payment_issue (direction, reference, kind, currency) VALUES ('IN', ?, 'UNKNOWN', 'VND')").param(payment).update();
            var once = new AtomicBoolean();
            Runnable refund = () -> {
                if (once.compareAndSet(false, true)) {
                    set("mock_gateway_payment", "merchant_ref", payment, "status = 'REFUNDED', refunded_amount = amount");
                    set("payment", "id", payment, "status = 'REFUNDED', updated_at = now()");
                }
            };
            doAnswer(call -> {
                if (before) {
                    refund.run();
                }
                Object answer = call.callRealMethod();
                refund.run();
                return answer;
            }).when(gatewayClient).find(payment);
            check();
            assertThat(once).isTrue();
            assertThat(issues(false, payment)).as("hoàn %s khi cổng trả lời", before ? "trước" : "sau").containsEntry("resolution", "GONE");
        }
    }

    /** Khách vẫn trả tiền trong lúc đối chiếu chạy đi chạy lại: không có báo động giả nào. */
    @Test
    void paymentsInFlightAreNotIssues() throws Exception {
        gateway(0, 0.3);
        List<UUID> orders = IntStream.range(0, 40).mapToObj(i -> order(hold(100 + i, 1), 100 + i)).toList();
        var checking = Thread.ofVirtual().start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                statement.check(started, Instant.now().plusSeconds(5));
            }
        });
        concurrently(i -> {
            Map payment = call(HttpMethod.POST, "/api/orders/" + orders.get(i) + "/payments", 100 + i, "unused", null).getBody();
            http.post().uri(payment.get("redirectUrl") + "?outcome=SUCCESS").retrieve().toBodilessEntity();
            payments.refundPending();
            return null;
        }, 40);
        await("all paid", () -> jdbc.sql("SELECT count(*) FROM orders WHERE performance_id = ? AND status = 'PAID'").param(perf).query(Long.class).single() == 40);
        checking.interrupt();
        checking.join();
        jdbc.sql("UPDATE statement_run SET status = 'FAILED', finished_at = now() WHERE status = 'RUNNING'").update();
        assertThat(jdbc.sql("SELECT count(*) FROM payment_issue i JOIN payment p ON p.id = i.reference JOIN orders o ON o.id = p.order_id WHERE o.performance_id = ?")
                .param(perf).query(Long.class).single()).isZero();
        awaitConsistent(CAPACITY - 40);
    }

    /** Sao kê nhiều trang, nhiều khoản cùng một thời điểm; ở một khoảng thời gian không test nào khác dùng. */
    @Test
    void readsEveryPageAndBothSides() {
        Instant day = Instant.parse("2020-01-01T00:00:00Z").plus(Duration.ofMinutes(ThreadLocalRandom.current().nextInt(1_000_000)));
        List<UUID> ids = IntStream.range(0, 2_500).mapToObj(i -> new UUID(day.toEpochMilli() << 16 | 0x7000 | i, 0x8000_0000_0000_0000L | i)).toList();
        for (UUID id : ids) {
            jdbc.sql("INSERT INTO payment (id, order_id, provider, amount, currency, status) VALUES (?, ?, 'mock', 7, 'VND', 'SUCCEEDED')")
                    .params(id, UUID.randomUUID()).update();
            jdbc.sql("INSERT INTO mock_gateway_payment (txn_id, merchant_ref, amount, currency, status, expires_at, created_at) VALUES (?, ?, 7, 'VND', 'SUCCEEDED', now(), ?)")
                    .params("t" + id, id, Timestamp.from(day)).update();
        }
        assertThat(check(day, day.plusSeconds(1))).containsEntry("transactions", 2_500).containsEntry("collected", 17_500).containsEntry("issues", 0);
        verify(gatewayClient, times(3)).statement(eq(StatementType.PAYMENT), eq(day), any(), any(), anyInt());

        jdbc.sql("DELETE FROM payment WHERE id = ?").param(ids.get(2_400)).update();
        jdbc.sql("DELETE FROM mock_gateway_payment WHERE merchant_ref = ?").param(ids.get(1_200)).update();
        // Cổng ghi giờ tạo sau ta một chút, nên khoản này nằm ngoài sao kê: phải hỏi lại chứ không được kết luận là thiếu
        jdbc.sql("UPDATE mock_gateway_payment SET created_at = ? WHERE merchant_ref = ?").params(Timestamp.from(day.plusSeconds(1)), ids.get(3)).update();
        assertThat(check(day, day.plusSeconds(1))).containsEntry("transactions", 2_498).containsEntry("issues", 2);
        assertThat(issue(ids.get(2_400))).containsEntry("kind", "UNKNOWN");
        assertThat(issue(ids.get(1_200))).containsEntry("kind", "MISSING_AT_GATEWAY").containsEntry("gatewayStatus", null);
        jdbc.sql("DELETE FROM payment_issue WHERE reference IN (?, ?)").params(ids.get(2_400), ids.get(1_200)).update();
        jdbc.sql("DELETE FROM payment WHERE id >= ? AND id <= ?").params(ids.getFirst(), ids.getLast()).update();
        jdbc.sql("DELETE FROM mock_gateway_payment WHERE merchant_ref >= ? AND merchant_ref <= ?").params(ids.getFirst(), ids.getLast()).update();
    }

    @Test
    void anUnreachableGatewayProvesNothing() {
        UUID payment = paid();
        gateway(1, 0);
        assertProblem(post("/api/admin/statement-checks", Map.of("from", started.toString(), "to", Instant.now().plusSeconds(5).toString())), 503,
                "gateway-unavailable");
        gateway(0, 0);
        assertThat(issue(payment)).isNull();
        assertThat(jdbc.sql("SELECT status FROM statement_run ORDER BY id DESC LIMIT 1").query(String.class).single()).isEqualTo("FAILED");
        check();
    }

    @Test
    void oneCheckAtATimeAndADeadOneDoesNotBlockForever() {
        jdbc.sql("INSERT INTO statement_run (from_at, to_at) VALUES (now(), now())").update();
        assertProblem(post("/api/admin/statement-checks", Map.of("from", started.toString(), "to", Instant.now().toString())), 409, "check-running");
        jdbc.sql("UPDATE statement_run SET heartbeat_at = now() - interval '3 minutes' WHERE status = 'RUNNING'").update();
        check();
        assertThat(jdbc.sql("SELECT count(*) FROM statement_run WHERE status = 'RUNNING'").query(Long.class).single()).isZero();

        long runs = jdbc.sql("SELECT count(*) FROM statement_run").query(Long.class).single();
        statement.scheduled(); // instance khác vừa chạy xong
        assertThat(jdbc.sql("SELECT count(*) FROM statement_run").query(Long.class).single()).isEqualTo(runs);
        jdbc.sql("UPDATE statement_run SET started_at = now() - interval '1 hour'").update();
        statement.scheduled();
        assertThat(jdbc.sql("SELECT count(*) FROM statement_run").query(Long.class).single()).isEqualTo(runs + 1);
    }

    @Test
    void moneySentToSellersIsCheckedToo() {
        UUID fine = payout("PAID", 100L);
        UUID waiting = payout("PENDING", 100L);
        UUID withheld = payout("WITHHELD", 100L);
        UUID never = payout("PAID", null);
        UUID wrong = payout("PAID", 99L);
        UUID unknown = UUID.randomUUID();
        jdbc.sql("INSERT INTO mock_gateway_payout (merchant_ref, user_id, amount, currency) VALUES (?, 1, 5, 'VND')").param(unknown).update();
        assertThat(((Number) check().get("paidOut")).longValue()).isGreaterThanOrEqualTo(404);
        assertThat(issue(fine)).isNull();
        assertThat(issue(waiting)).isNull();
        assertThat(issue(withheld)).containsEntry("kind", "SENT_BUT_WITHHELD").containsEntry("direction", "OUT");
        assertThat(issue(never)).containsEntry("kind", "MISSING_AT_GATEWAY");
        assertThat(issue(wrong)).containsEntry("kind", "AMOUNT_MISMATCH");
        assertThat(issue(unknown)).containsEntry("kind", "UNKNOWN");
        assertThat(refund(unknown)).as("tiền đã ra khỏi túi, không có gì để hoàn").containsEntry("failed", List.of(failure(unknown, "issue-not-found")));
        jdbc.sql("UPDATE resale_payout SET status = 'APPROVED' WHERE order_id = ?").param(withheld).update();
        check();
        assertThat(issue(withheld)).isNull();
    }

    /** @param sent số tiền cổng đã chuyển; null = chưa */
    private UUID payout(String status, Long sent) {
        UUID listing = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO resale_listing (id, ticket_id, seller_id, performance_id, price_zone_id, price, currency, status, closes_at)
                VALUES (?, gen_random_uuid(), 1, -1, 1, 100, 'VND', 'SOLD', now())""").param(listing).update();
        jdbc.sql("""
                INSERT INTO resale_order (id, listing_id, buyer_id, performance_id, price, currency, status, idempotency_key, expires_at, new_ticket_id)
                VALUES (?, ?, 2, -1, 100, 'VND', 'PAID', ?::text, now(), gen_random_uuid())""").params(order, listing, order).update();
        jdbc.sql("INSERT INTO resale_payout (order_id, seller_id, amount, currency, status, due_at) VALUES (?, 1, 100, 'VND', ?, now() + interval '1 day')")
                .params(order, status).update();
        if (sent != null) {
            jdbc.sql("INSERT INTO mock_gateway_payout (merchant_ref, user_id, amount, currency) VALUES (?, 1, ?, 'VND')").params(order, sent).update();
        }
        return order;
    }

    @Test
    void rejectsNonsense() {
        String now = Instant.now().toString();
        assertThat(post("/api/admin/statement-checks", Map.of("from", now)).getStatusCode().value()).isEqualTo(400);
        assertThat(post("/api/admin/statement-checks", Map.of("from", now, "to", now)).getStatusCode().value()).isEqualTo(400);
        assertThat(post("/api/admin/statement-checks", Map.of("from", "2020-01-01T00:00:00Z", "to", now)).getStatusCode().value()).isEqualTo(400);
        assertThat(post("/api/admin/payment-issues/refund", Map.of("references", List.of())).getStatusCode().value()).isEqualTo(400);
        assertThat(call(HttpMethod.GET, "/api/admin/payment-issues?limit=0", ADMIN, "unused", null).getStatusCode().value()).isEqualTo(400);
        assertThat(call(HttpMethod.GET, "/api/admin/payment-issues?after=" + UUID.randomUUID(), ADMIN, "unused", null).getStatusCode().value()).isEqualTo(404);
    }
}
