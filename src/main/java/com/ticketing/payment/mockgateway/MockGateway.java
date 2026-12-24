package com.ticketing.payment.mockgateway;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import com.ticketing.payment.internal.PaymentProperties;
import com.ticketing.payment.internal.WebhookSignature;
import com.ticketing.shared.BusinessException;

import tools.jackson.databind.json.JsonMapper;

/**
 * Cổng thanh toán giả lập (kiểu VNPay/MoMo) cho dev và load test: chậm, lỗi, webhook trùng/trễ/mất. Đóng vai hệ thống
 * ngoài: chỉ dùng chung khoá ký với module payment, còn lại qua HTTP. Không dùng cho môi trường thật.
 */
@RestController
@ConditionalOnProperty("ticketing.payment.mock-gateway-enabled")
class MockGateway {

    private static final Logger log = LoggerFactory.getLogger(MockGateway.class);
    private static final int WEBHOOK_ATTEMPTS = 6;

    /**
     * @param latencyMs            độ trễ mỗi lời gọi từ merchant
     * @param failureRate          tỉ lệ trả 503. Một nửa số đó xảy ra SAU khi đã làm xong việc, như khi mất response
     * @param duplicateWebhookRate tỉ lệ gửi webhook hai lần
     * @param webhookDelayMs       mỗi webhook trễ ngẫu nhiên trong [0, webhookDelayMs]
     * @param dropWebhookRate      tỉ lệ không gửi webhook
     */
    record Config(int latencyMs, double failureRate, double duplicateWebhookRate, int webhookDelayMs, double dropWebhookRate) {
    }

    enum Outcome {
        SUCCESS, FAIL
    }

    record CreateTxn(UUID merchantRef, long amount, String currency, Instant expiresAt, String notifyUrl) {
    }

    /** @param status {@code REFUNDED} khi đã hoàn hết; mới hoàn một phần thì vẫn là {@code SUCCEEDED} */
    record Txn(String providerTxnId, UUID merchantRef, long amount, long refundedAmount, String currency, String status, String redirectUrl) {
    }

    /** @param amount null = toàn bộ phần chưa hoàn */
    record Refund(UUID refundRef, UUID merchantRef, Long amount) {
    }

    private final JdbcClient jdbc;
    private final PaymentProperties props;
    private final Environment env;
    private final Clock clock;
    private final JsonMapper json;
    private final RestClient http = RestClient.create();
    private volatile Config config = new Config(0, 0, 0, 0, 0);

    MockGateway(JdbcClient jdbc, PaymentProperties props, Environment env, Clock clock, JsonMapper json) {
        this.jdbc = jdbc;
        this.props = props;
        this.env = env;
        this.clock = clock;
        this.json = json;
    }

    @GetMapping("/mock-gateway/config")
    Config config() {
        return config;
    }

    @PutMapping("/mock-gateway/config")
    Config configure(@RequestBody Config c) {
        if (c.latencyMs() < 0 || c.webhookDelayMs() < 0 || !isRate(c.failureRate()) || !isRate(c.duplicateWebhookRate())
                || !isRate(c.dropWebhookRate())) {
            throw BusinessException.invalid("delays must be >= 0 and rates between 0 and 1");
        }
        config = c;
        return c;
    }

    private static boolean isRate(double v) {
        return v >= 0 && v <= 1;
    }

    // ---------- merchant gọi ----------

    @PostMapping("/mock-gateway/payments")
    Txn create(@RequestBody CreateTxn req) {
        return unreliable(() -> {
            jdbc.sql("""
                    INSERT INTO mock_gateway_payment (txn_id, merchant_ref, amount, currency, status, expires_at, notify_url)
                    VALUES (?, ?, ?, ?, 'PENDING', ?, nullif(?, '')) ON CONFLICT (merchant_ref) DO NOTHING""")
                    .params("txn_" + UUID.randomUUID(), req.merchantRef(), req.amount(), req.currency(),
                            Timestamp.from(req.expiresAt()), req.notifyUrl())
                    .update();
            return find("merchant_ref = ?", req.merchantRef());
        });
    }

    @GetMapping("/mock-gateway/payments")
    Txn lookup(@RequestParam UUID merchantRef) {
        return unreliable(() -> find("merchant_ref = ?", merchantRef));
    }

    @PostMapping("/mock-gateway/refunds")
    Txn refund(@RequestBody Refund r) {
        return unreliable(() -> {
            jdbc.sql("""
                    WITH r AS (INSERT INTO mock_gateway_refund (refund_ref, merchant_ref, amount)
                               SELECT ?, merchant_ref, coalesce(?::bigint, amount - refunded_amount) FROM mock_gateway_payment
                               WHERE merchant_ref = ? AND status = 'SUCCEEDED' AND refunded_amount + coalesce(?::bigint, 0) <= amount
                               ON CONFLICT DO NOTHING RETURNING amount)
                    UPDATE mock_gateway_payment p SET refunded_amount = p.refunded_amount + r.amount,
                           status = CASE WHEN p.refunded_amount + r.amount = p.amount THEN 'REFUNDED' ELSE p.status END
                    FROM r WHERE p.merchant_ref = ?""")
                    .params(r.refundRef(), r.amount(), r.merchantRef(), r.amount(), r.merchantRef()).update();
            Txn txn = find("merchant_ref = ?", r.merchantRef());
            if (jdbc.sql("SELECT count(*) FROM mock_gateway_refund WHERE refund_ref = ? AND merchant_ref = ?").params(r.refundRef(), r.merchantRef())
                    .query(Long.class).single() == 0) {
                throw new BusinessException(HttpStatus.CONFLICT, "not-refundable",
                        "Transaction is %s, %d of %d refunded".formatted(txn.status(), txn.refundedAmount(), txn.amount()));
            }
            return txn;
        });
    }

    record Payout(UUID merchantRef, long userId, long amount, String currency) {
    }

    @PostMapping("/mock-gateway/payouts")
    void payOut(@RequestBody Payout req) {
        unreliable(() -> jdbc.sql("""
                INSERT INTO mock_gateway_payout (merchant_ref, user_id, amount, currency) VALUES (?, ?, ?, ?)
                ON CONFLICT (merchant_ref) DO NOTHING""").params(req.merchantRef(), req.userId(), req.amount(), req.currency()).update());
    }

    @GetMapping("/mock-gateway/payouts")
    Payout payout(@RequestParam UUID merchantRef) {
        return unreliable(() -> jdbc.sql("SELECT merchant_ref, user_id, amount, currency FROM mock_gateway_payout WHERE merchant_ref = ?").param(merchantRef)
                .query(Payout.class).optional().orElseThrow(() -> BusinessException.notFound("payout", merchantRef)));
    }

    enum StatementType {
        PAYMENT, PAYOUT
    }

    record Line(UUID reference, long amount, long refunded, String currency, String status) {
    }

    record Statement(List<Line> lines) {
    }

    /** Sao kê: mọi khoản tiền đã đổi chủ, tạo trong [from, to). Trang sau bắt đầu ngay sau {@code after}, là reference cuối của trang trước. */
    @GetMapping("/mock-gateway/statement")
    Statement statement(@RequestParam StatementType type, @RequestParam Instant from, @RequestParam Instant to, @RequestParam(required = false) UUID after,
            @RequestParam(defaultValue = "1000") int limit) {
        String table = type == StatementType.PAYMENT ? "mock_gateway_payment" : "mock_gateway_payout";
        return unreliable(() -> new Statement(jdbc.sql("""
                SELECT merchant_ref AS reference, amount, %s AS refunded, currency, %s AS status FROM %s
                WHERE created_at >= ? AND created_at < ? %s
                  AND (created_at, merchant_ref) > (coalesce((SELECT created_at FROM %s WHERE merchant_ref = ?), '-infinity'), coalesce(?, ?::uuid))
                ORDER BY created_at, merchant_ref LIMIT ?""".formatted(type == StatementType.PAYMENT ? "refunded_amount" : "0", type == StatementType.PAYMENT ? "status" : "'SENT'", table,
                        type == StatementType.PAYMENT ? "AND status IN ('SUCCEEDED', 'REFUNDED')" : "", table))
                .params(Timestamp.from(from), Timestamp.from(to), after, after, new UUID(0, 0), Math.min(limit, 1000)).query(Line.class).list()));
    }

    private <T> T unreliable(Supplier<T> work) {
        Config c = config;
        pause(c.latencyMs());
        boolean fail = chance(c.failureRate());
        if (fail && chance(0.5)) {
            throw unavailable();
        }
        T result = work.get();
        if (fail) {
            throw unavailable();
        }
        return result;
    }

    private static BusinessException unavailable() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "mock-gateway-error", "Simulated gateway failure");
    }

    // ---------- user trả tiền ----------

    @PostMapping("/mock-gateway/pay/{txnId}")
    Txn pay(@PathVariable String txnId, @RequestParam Outcome outcome) {
        int changed = jdbc.sql("""
                UPDATE mock_gateway_payment SET status = ? WHERE txn_id = ? AND status = 'PENDING' AND expires_at > ?""")
                .params(outcome == Outcome.SUCCESS ? "SUCCEEDED" : "FAILED", txnId, Timestamp.from(clock.instant())).update();
        Txn txn = find("txn_id = ?", txnId);
        if (changed == 0) {
            throw new BusinessException(HttpStatus.CONFLICT, "transaction-closed", "Transaction is " + txn.status());
        }
        Config c = config;
        if (!chance(c.dropWebhookRate())) {
            byte[] body = json.writeValueAsBytes(Map.of("eventId", "evt_" + UUID.randomUUID(), "providerTxnId", txnId,
                    "merchantRef", txn.merchantRef(), "amount", txn.amount(), "status", txn.status()));
            String url = jdbc.sql("SELECT coalesce(notify_url, ?) FROM mock_gateway_payment WHERE txn_id = ?")
                    .params("http://localhost:" + env.getProperty("local.server.port") + "/api/payments/webhooks/mock", txnId).query(String.class).single();
            int copies = chance(c.duplicateWebhookRate()) ? 2 : 1;
            for (int i = 0; i < copies; i++) {
                Thread.ofVirtual().name("mock-webhook").start(() -> deliver(url, body, c.webhookDelayMs()));
            }
        }
        return txn;
    }

    /** Gửi tới khi nhận 2xx, giãn dần 0,5s, 1s, 2s... Hết lượt thì thôi: merchant phải tự đối soát. */
    private void deliver(String url, byte[] body, int maxDelayMs) {
        pause(maxDelayMs == 0 ? 0 : ThreadLocalRandom.current().nextInt(maxDelayMs + 1));
        for (int attempt = 0; attempt < WEBHOOK_ATTEMPTS; attempt++) {
            try {
                http.post().uri(url).contentType(MediaType.APPLICATION_JSON)
                        .header(WebhookSignature.HEADER, WebhookSignature.sign(props.webhookSecret(), body))
                        .body(body).retrieve().toBodilessEntity();
                return;
            } catch (RuntimeException e) {
                log.debug("Webhook attempt {} failed: {}", attempt + 1, e.toString());
                pause(500L << attempt);
            }
        }
        log.warn("Webhook gave up after {} attempts", WEBHOOK_ATTEMPTS);
    }

    private Txn find(String where, Object param) {
        return jdbc.sql("""
                SELECT txn_id, merchant_ref, amount, currency, refunded_amount,
                       CASE WHEN status = 'PENDING' AND expires_at <= ? THEN 'EXPIRED' ELSE status END
                FROM mock_gateway_payment WHERE %s""".formatted(where))
                .params(Timestamp.from(clock.instant()), param)
                .query((rs, i) -> new Txn(rs.getString(1), rs.getObject(2, UUID.class), rs.getLong(3), rs.getLong(5), rs.getString(4), rs.getString(6),
                        "/mock-gateway/pay/" + rs.getString(1)))
                .optional().orElseThrow(() -> BusinessException.notFound("transaction", param));
    }

    private static boolean chance(double rate) {
        return ThreadLocalRandom.current().nextDouble() < rate;
    }

    private static void pause(long ms) {
        if (ms > 0) {
            try {
                Thread.sleep(Duration.ofMillis(ms));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
