package com.ticketing.payment.internal;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.ticketing.payment.internal.GatewayBreaker.Permit;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;

/** Gọi cổng thanh toán. Mọi lời gọi idempotent theo mã tham chiếu, nên timeout thì cứ gọi lại. */
@Component
class GatewayClient {

    static final String PROVIDER = "mock";

    enum TxnStatus {
        PENDING, SUCCEEDED, FAILED, EXPIRED, REFUNDED
    }

    record CreateTxn(UUID merchantRef, long amount, String currency, Instant expiresAt, String notifyUrl) {
    }

    /** @param status {@code REFUNDED} khi đã hoàn hết; mới hoàn một phần thì vẫn là {@code SUCCEEDED} */
    record Txn(String providerTxnId, UUID merchantRef, long amount, long refundedAmount, String currency, TxnStatus status, String redirectUrl) {
    }

    enum StatementType {
        PAYMENT, PAYOUT
    }

    /** @param status SUCCEEDED hoặc REFUNDED; khoản chuyển ra thì luôn là SENT */
    record StatementLine(UUID reference, long amount, long refunded, String currency, String status) {
    }

    private record StatementPage(List<StatementLine> lines) {
    }

    record Payout(UUID merchantRef, long userId, long amount, String currency) {
    }

    private final PaymentProperties props;
    private final Environment env;
    private final RestClient http;
    private final GatewayBreaker breaker;

    GatewayClient(PaymentProperties props, Environment env, MeterRegistry meters, ObservationRegistry observations) {
        this.props = props;
        this.env = env;
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        requests.setReadTimeout(props.gatewayTimeout());
        this.http = RestClient.builder().observationRegistry(observations).requestFactory(requests).build();
        this.breaker = new GatewayBreaker(props.gatewayOpenFor(), System::nanoTime);
        meters.gauge("ticketing.payment.gateway.open", breaker, b -> b.isOpen() ? 1 : 0);
    }

    Txn create(CreateTxn request) {
        return call(() -> http.post().uri(url("/mock-gateway/payments")).body(request).retrieve().body(Txn.class));
    }

    /** @return rỗng nếu cổng không biết giao dịch này */
    Optional<Txn> find(UUID merchantRef) {
        return call(() -> {
            try {
                return Optional.ofNullable(http.get().uri(url("/mock-gateway/payments?merchantRef={ref}"), merchantRef)
                        .retrieve().body(Txn.class));
            } catch (HttpClientErrorException.NotFound e) {
                return Optional.empty();
            }
        });
    }

    private record Refund(UUID refundRef, UUID merchantRef, Long amount) {
    }

    /** Hoàn một phần. Gọi lại với cùng {@code refundRef} thì cổng không hoàn thêm. */
    void refund(UUID refundRef, UUID merchantRef, long amount) {
        send(new Refund(refundRef, merchantRef, amount));
    }

    /** Hoàn mọi thứ cổng còn giữ của giao dịch này, dù ta tưởng là bao nhiêu. */
    void refundRest(UUID merchantRef) {
        send(new Refund(merchantRef, merchantRef, null));
    }

    private void send(Refund refund) {
        call(() -> http.post().uri(url("/mock-gateway/refunds")).body(refund).retrieve().toBodilessEntity());
    }

    void payOut(Payout request) {
        call(() -> http.post().uri(url("/mock-gateway/payouts")).body(request).retrieve().toBodilessEntity());
    }

    /** @return rỗng nếu cổng chưa chuyển khoản này */
    Optional<Payout> findPayout(UUID merchantRef) {
        return call(() -> {
            try {
                return Optional.ofNullable(http.get().uri(url("/mock-gateway/payouts?merchantRef={ref}"), merchantRef).retrieve().body(Payout.class));
            } catch (HttpClientErrorException.NotFound e) {
                return Optional.empty();
            }
        });
    }

    /** Mọi khoản đã đổi chủ, tạo ở cổng trong [from, to), theo giờ tạo. Trạng thái là của lúc hỏi. */
    List<StatementLine> statement(StatementType type, Instant from, Instant to, UUID after, int limit) {
        String query = "/mock-gateway/statement?type={type}&from={from}&to={to}&limit={limit}" + (after == null ? "" : "&after={after}");
        Object[] vars = after == null ? new Object[] { type, from, to, limit } : new Object[] { type, from, to, limit, after };
        return call(() -> http.get().uri(url(query), vars).retrieve().body(StatementPage.class).lines());
    }

    /**
     * Đang ngắt mạch thì đứng chờ tới lúc cổng sống lại hoặc hết {@code atMost}. Cho job không được bỏ dở cả vòng; không dùng trước việc chuyển tiền ra,
     * vì chờ xong thì lần hỏi vùng kia ngay trước đó đã cũ.
     */
    void awaitClosed(Duration atMost) {
        long deadline = System.nanoTime() + atMost.toNanos();
        while (breaker.isOpen() && System.nanoTime() - deadline < 0) {
            if (probe()) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Hỏi một giao dịch không có thật: 404 cũng là một câu trả lời. */
    private boolean probe() {
        try {
            find(new UUID(0, 0));
            return true;
        } catch (BusinessException e) {
            return false;
        }
    }

    private <T> T call(Supplier<T> request) {
        Permit permit = breaker.tryAcquire();
        if (permit == Permit.REFUSED) {
            throw unavailable();
        }
        boolean answered = false;
        try {
            T result = request.get();
            answered = true;
            return result;
        } catch (RestClientException e) {
            answered = e instanceof HttpStatusCodeException s && s.getStatusCode().is4xxClientError();
            throw unavailable();
        } finally {
            breaker.done(permit, answered);
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "gateway-unavailable", "The payment gateway did not answer, retry shortly");
    }

    /** Tham số để dạng {@code {tên}}: đường dẫn là nhãn của metric, ghép sẵn id vào thì mỗi giao dịch thành một chuỗi số đo riêng. */
    private String url(String path) {
        String base = props.gatewayUrl();
        return (base == null || base.isBlank() ? "http://localhost:" + env.getProperty("local.server.port") : base) + path;
    }
}
