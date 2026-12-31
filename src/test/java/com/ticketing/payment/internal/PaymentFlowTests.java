package com.ticketing.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.SaleFlowTest;

/** Thanh toán qua cổng giả lập: webhook trùng/trễ/mất/giả, cổng lỗi, hoàn tiền. Chạy trên v2b và v3 (lớp con). */
@TestPropertySource(properties = { "ticketing.payment.reconcile-after=2s", "ticketing.payment.job-interval=300ms",
        "ticketing.payment.gateway-timeout=2s" })
@SuppressWarnings({ "unchecked", "rawtypes" })
abstract class PaymentFlowTests extends SaleFlowTest {

    @Autowired
    PaymentProperties props;
    @Autowired
    PaymentService payments;
    @Autowired
    GatewayClient gatewayClient;

    @BeforeEach
    void perfectGateway() {
        gateway(0, 0, 0, 0);
        gatewayClient.awaitClosed(Duration.ofSeconds(5)); // test trước có thể đã làm ngắt mạch
    }

    void gateway(double failureRate, double duplicateRate, int delayMs, double dropRate) {
        http.put().uri("/mock-gateway/config").body(Map.of("latencyMs", 0, "failureRate", failureRate,
                "duplicateWebhookRate", duplicateRate, "webhookDelayMs", delayMs, "dropWebhookRate", dropRate))
                .retrieve().toBodilessEntity();
    }

    ResponseEntity<Map> start(UUID orderId, long user) {
        return call(HttpMethod.POST, "/api/orders/" + orderId + "/payments", user, "unused", null);
    }

    Map startOk(UUID orderId) {
        var res = start(orderId, USER);
        assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
        return res.getBody();
    }

    ResponseEntity<Map> pay(Map payment, String outcome) {
        return http.post().uri(payment.get("redirectUrl") + "?outcome=" + outcome).retrieve().toEntity(Map.class);
    }

    String paymentStatus(Object paymentId) {
        return jdbc.sql("SELECT status FROM payment WHERE id = ?").param(UUID.fromString((String) paymentId))
                .query(String.class).single();
    }

    private String gatewayStatus(Object paymentId) {
        return jdbc.sql("SELECT status FROM mock_gateway_payment WHERE merchant_ref = ?")
                .param(UUID.fromString((String) paymentId)).query(String.class).single();
    }

    private int webhook(String eventId, Map payment, long amount, String status) {
        String body = """
                {"eventId":"%s","providerTxnId":"x","merchantRef":"%s","amount":%d,"status":"%s"}"""
                .formatted(eventId, payment.get("paymentId"), amount, status);
        return webhook(body, WebhookSignature.sign(props.webhookSecret(), body.getBytes(StandardCharsets.UTF_8)));
    }

    private int webhook(String body, String signature) {
        return http.post().uri("/api/payments/webhooks/mock").contentType(MediaType.APPLICATION_JSON)
                .header(WebhookSignature.HEADER, signature).body(body).retrieve().toBodilessEntity().getStatusCode().value();
    }

    UUID newOrder(int quantity) {
        UUID holdId = hold(USER, quantity);
        awaitHoldInDatabase(holdId);
        return order(holdId, USER);
    }

    @Test
    void payingAnOrderSellsItsTickets() throws Exception {
        UUID orderId = newOrder(2);
        Set<Object> ids = ConcurrentHashMap.newKeySet();
        concurrently(i -> ids.add(startOk(orderId).get("paymentId")), 10); // bấm nhiều lần: một giao dịch
        assertThat(ids).hasSize(1);
        assertThat(start(orderId, 2).getStatusCode().value()).isEqualTo(404);

        Map payment = startOk(orderId);
        assertThat(((Number) payment.get("amount")).longValue()).isEqualTo(2 * PRICE);
        assertThat(pay(payment, "SUCCESS").getStatusCode().value()).isEqualTo(200);
        await("order paid", () -> orderStatus(orderId).equals("PAID"));
        assertThat(paymentStatus(payment.get("paymentId"))).isEqualTo("SUCCEEDED");
        assertProblem(start(orderId, USER), 409, "order-not-payable");
        awaitConsistent(CAPACITY - 2);
    }

    @Test
    void duplicateWebhooksAreProcessedOnce() throws Exception {
        UUID orderId = newOrder(1);
        Map payment = startOk(orderId);
        concurrently(i -> { // cùng event, và các event khác nhau cho cùng giao dịch
            assertThat(webhook(i % 2 == 0 ? "same-" + orderId : "evt-" + i + orderId, payment, PRICE, "SUCCEEDED")).isEqualTo(200);
            return null;
        }, 16);
        assertThat(webhook("late-" + orderId, payment, PRICE, "FAILED")).isEqualTo(200);
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        assertThat(paymentStatus(payment.get("paymentId"))).isEqualTo("SUCCEEDED");
        awaitConsistent(CAPACITY - 1);
    }

    @Test
    void forgedOrBrokenWebhooksAreRejected() {
        UUID orderId = newOrder(1);
        Map payment = startOk(orderId);
        String body = """
                {"eventId":"forged","merchantRef":"%s","amount":%d,"status":"SUCCEEDED"}""".formatted(payment.get("paymentId"), PRICE);
        assertThat(webhook(body, "hmac-sha256=00")).isEqualTo(401);
        assertThat(webhook(body, WebhookSignature.sign("wrong-key", body.getBytes(StandardCharsets.UTF_8)))).isEqualTo(401);
        assertThat(webhook("{", WebhookSignature.sign(props.webhookSecret(), "{".getBytes(StandardCharsets.UTF_8)))).isEqualTo(400);
        assertThat(webhook("unknown-" + orderId, Map.of("paymentId", UUID.randomUUID()), PRICE, "SUCCEEDED")).isEqualTo(404);
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_PROCESSING");
    }

    @Test
    void lostWebhookIsFoundByReconciliation() {
        gateway(0, 0, 0, 1);
        UUID orderId = newOrder(1);
        pay(startOk(orderId), "SUCCESS");
        await("order paid", () -> orderStatus(orderId).equals("PAID"));
        awaitConsistent(CAPACITY - 1);
    }

    @Test
    void abandonedPaymentFailsWhenTheTransactionExpires() {
        UUID orderId = newOrder(1);
        Map payment = startOk(orderId);
        sleep(2_600); // đã quá reconcile-after nhưng cổng còn PENDING
        assertThat(paymentStatus(payment.get("paymentId"))).isEqualTo("INITIATED");
        jdbc.sql("UPDATE mock_gateway_payment SET expires_at = now() WHERE merchant_ref = ?")
                .param(UUID.fromString((String) payment.get("paymentId"))).update();
        await("payment failed", () -> paymentStatus(payment.get("paymentId")).equals("FAILED"));
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_FAILED");
        assertThat(pay(payment, "SUCCESS").getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void gatewayOutageCanBeRetriedWithoutASecondTransaction() {
        UUID orderId = newOrder(1);
        gateway(1, 0, 0, 0);
        assertProblem(start(orderId, USER), 503, "gateway-unavailable");
        assertProblem(start(orderId, USER), 503, "gateway-unavailable");
        gateway(0, 0, 0, 0);
        pay(startOk(orderId), "SUCCESS");
        await("order paid", () -> orderStatus(orderId).equals("PAID"));
        assertThat(jdbc.sql("SELECT count(*) FROM payment WHERE order_id = ?").param(orderId).query(Long.class).single())
                .isEqualTo(1);
    }

    /** Cổng vừa chậm vừa chết: khách không phải lần lượt chờ. Khoản đã trả lúc đó, mất cả webhook, vẫn được tìm ra khi cổng sống lại. */
    @Test
    void aDeadGatewayIsNotWaitedForAndLostPaymentsAreFoundAfterwards() throws Exception {
        UUID paidOrder = newOrder(1);
        gateway(0, 0, 0, 1);
        pay(startOk(paidOrder), "SUCCESS");
        UUID orderId = newOrder(1);
        http.put().uri("/mock-gateway/config").body(Map.of("latencyMs", 400, "failureRate", 1, "duplicateWebhookRate", 0, "webhookDelayMs", 0, "dropWebhookRate", 1))
                .retrieve().toBodilessEntity();
        concurrently(i -> start(orderId, USER), 20);
        long begin = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            assertProblem(start(orderId, USER), 503, "gateway-unavailable");
        }
        assertThat(Duration.ofNanos(System.nanoTime() - begin)).as("lần lượt chờ thì mất 8 giây").isLessThan(Duration.ofSeconds(4));

        gateway(0, 0, 0, 0);
        await("lost payment found", () -> orderStatus(paidOrder).equals("PAID"));
        await("the gateway is used again", () -> start(orderId, USER).getStatusCode().value() == 200);
    }

    /** Giao dịch đầu báo hỏng, user trả lại bằng giao dịch hai, rồi giao dịch đầu hoá ra thành công. */
    @Test
    void secondChargeForAPaidOrderIsRefunded() {
        UUID orderId = newOrder(1);
        Map first = startOk(orderId);
        pay(first, "FAIL");
        await("payment failed", () -> orderStatus(orderId).equals("PAYMENT_FAILED"));
        Map second = startOk(orderId);
        assertThat(second.get("paymentId")).isNotEqualTo(first.get("paymentId"));
        pay(second, "SUCCESS");
        await("order paid", () -> orderStatus(orderId).equals("PAID"));

        jdbc.sql("UPDATE mock_gateway_payment SET status = 'SUCCEEDED' WHERE merchant_ref = ?")
                .param(UUID.fromString((String) first.get("paymentId"))).update();
        assertThat(webhook("late-ok-" + orderId, first, PRICE, "SUCCEEDED")).isEqualTo(200);
        await("first charge refunded", () -> paymentStatus(first.get("paymentId")).equals("REFUNDED"));
        assertThat(gatewayStatus(first.get("paymentId"))).isEqualTo("REFUNDED");
        assertThat(paymentStatus(second.get("paymentId"))).isEqualTo("SUCCEEDED");
        assertThat(orderStatus(orderId)).isEqualTo("PAID");
        awaitConsistent(CAPACITY - 1);
    }

    @Test
    void moneyForAnExpiredOrderIsRefundedEvenIfTheGatewayIsFlaky() {
        UUID orderId = newOrder(1);
        Map payment = startOk(orderId);
        expiredSince(orderId, Duration.ofMinutes(3));
        await("order expired", () -> orderStatus(orderId).equals("EXPIRED"));
        gateway(0.6, 1, 0, 0);
        pay(payment, "SUCCESS");
        await("refunded", () -> paymentStatus(payment.get("paymentId")).equals("REFUNDED"));
        assertThat(gatewayStatus(payment.get("paymentId"))).isEqualTo("REFUNDED");
        assertThat(orderStatus(orderId)).isEqualTo("EXPIRED");
        assertThat(jdbc.sql("SELECT count(*) FROM notification WHERE dedup_key = ?").param("refund:" + payment.get("paymentId"))
                .query(Long.class).single()).isEqualTo(1);
        awaitConsistent(CAPACITY);
    }

    @Test
    void wrongAmountIsRefundedAndDoesNotPayTheOrder() {
        UUID orderId = newOrder(1);
        Map payment = startOk(orderId);
        jdbc.sql("UPDATE mock_gateway_payment SET amount = 1 WHERE merchant_ref = ?")
                .param(UUID.fromString((String) payment.get("paymentId"))).update();
        pay(payment, "SUCCESS");
        await("refunded", () -> paymentStatus(payment.get("paymentId")).equals("REFUNDED"));
        assertThat(orderStatus(orderId)).isEqualTo("PAYMENT_FAILED");
    }

    /** Hỏi cổng tuần tự thì webhook mất bị phát hiện sau khi vé đã bị thu hồi. */
    @Test
    void reconciliationAsksTheGatewayInParallel() {
        http.put().uri("/mock-gateway/config").body(Map.of("latencyMs", 100, "failureRate", 0, "duplicateWebhookRate", 0,
                "webhookDelayMs", 0, "dropWebhookRate", 0)).retrieve().toBodilessEntity();
        jdbc.sql("""
                WITH p AS (INSERT INTO payment (id, order_id, provider, amount, status, created_at)
                           SELECT gen_random_uuid(), gen_random_uuid(), 'mock', 1, 'INITIATED', now() - interval '1 hour'
                           FROM generate_series(1, 80) RETURNING id)
                INSERT INTO mock_gateway_payment (txn_id, merchant_ref, amount, currency, status, expires_at)
                SELECT 'parallel_' || id, id, 1, 'VND', 'PENDING', now() + interval '1 hour' FROM p""").update();
        try {
            long start = System.nanoTime();
            assertThat(payments.reconcile()).isGreaterThanOrEqualTo(80);
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isGreaterThan(Duration.ofMillis(80 / props.jobConcurrency() * 100 - 50)) // có giới hạn
                    .isLessThan(Duration.ofMillis(80 * 100 / 2)); // tuần tự mất 8 giây
        } finally {
            jdbc.sql("UPDATE payment SET status = 'FAILED' WHERE provider_txn_id IS NULL AND amount = 1").update();
        }
    }

    /** Mọi thứ hỏng cùng lúc. Cuối cùng: tiền giữ lại đúng bằng tiền của các đơn PAID, phần còn lại đã hoàn. */
    @Test
    void moneyAndTicketsAddUpAfterAWebhookStorm() throws Exception {
        gateway(0.3, 0.5, 800, 0.3);
        int n = 40;
        concurrently(i -> {
            long user = 1_000 + i;
            UUID orderId = order(hold(user, 1), user);
            ResponseEntity<Map> res;
            do {
                res = start(orderId, user);
            } while (res.getStatusCode().value() == 503);
            assertThat(res.getStatusCode().value()).as("%s", res.getBody()).isEqualTo(200);
            pay(res.getBody(), i % 4 == 0 ? "FAIL" : "SUCCESS");
            return null;
        }, n);
        await("no payment in flight", () -> jdbc.sql("""
                SELECT count(*) FROM payment p JOIN orders o ON o.id = p.order_id
                WHERE o.performance_id = ? AND p.status IN ('INITIATED', 'REFUND_PENDING')""")
                .param(perf).query(Long.class).single() == 0);
        assertThat(count("orders WHERE performance_id = ? AND status = 'PAID'")).isEqualTo(n * 3 / 4);
        assertThat(count("orders WHERE performance_id = ? AND status = 'PAYMENT_FAILED'")).isEqualTo(n / 4);
        long kept = jdbc.sql("""
                SELECT coalesce(sum(g.amount), 0) FROM mock_gateway_payment g JOIN payment p ON p.id = g.merchant_ref
                JOIN orders o ON o.id = p.order_id WHERE o.performance_id = ? AND g.status = 'SUCCEEDED'""")
                .param(perf).query(Long.class).single();
        assertThat(kept).isEqualTo(n * 3 / 4 * PRICE);
        awaitConsistent(CAPACITY - n); // đơn trả tiền hỏng còn giữ vé tới khi hết hạn
    }

    private long count(String fromWhere) {
        return jdbc.sql("SELECT count(*) FROM " + fromWhere).param(perf).query(Long.class).single();
    }
}
