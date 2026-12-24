package com.ticketing.payment.internal;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.ticketing.shared.BusinessException;

/** Gọi cổng thanh toán. Mọi lời gọi idempotent theo mã tham chiếu, nên timeout thì cứ gọi lại. */
@Component
class GatewayClient {

    static final String PROVIDER = "mock";

    enum TxnStatus {
        PENDING, SUCCEEDED, FAILED, EXPIRED, REFUNDED
    }

    record CreateTxn(UUID merchantRef, long amount, String currency, Instant expiresAt, String notifyUrl) {
    }

    record Txn(String providerTxnId, UUID merchantRef, long amount, TxnStatus status, String redirectUrl) {
    }

    record Payout(UUID merchantRef, long userId, long amount, String currency) {
    }

    private final PaymentProperties props;
    private final Environment env;
    private final RestClient http;

    GatewayClient(PaymentProperties props, Environment env) {
        this.props = props;
        this.env = env;
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
        requests.setReadTimeout(props.gatewayTimeout());
        this.http = RestClient.builder().requestFactory(requests).build();
    }

    Txn create(CreateTxn request) {
        return call(() -> http.post().uri(url("/mock-gateway/payments")).body(request).retrieve().body(Txn.class));
    }

    /** @return rỗng nếu cổng không biết giao dịch này */
    Optional<Txn> find(UUID merchantRef) {
        return call(() -> {
            try {
                return Optional.ofNullable(http.get().uri(url("/mock-gateway/payments?merchantRef=" + merchantRef))
                        .retrieve().body(Txn.class));
            } catch (HttpClientErrorException.NotFound e) {
                return Optional.empty();
            }
        });
    }

    void refund(UUID merchantRef) {
        call(() -> http.post().uri(url("/mock-gateway/refunds?merchantRef=" + merchantRef)).retrieve().toBodilessEntity());
    }

    void payOut(Payout request) {
        call(() -> http.post().uri(url("/mock-gateway/payouts")).body(request).retrieve().toBodilessEntity());
    }

    private <T> T call(java.util.function.Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientException e) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "gateway-unavailable",
                    "The payment gateway did not answer, retry shortly");
        }
    }

    private String url(String path) {
        String base = props.gatewayUrl();
        return (base == null || base.isBlank() ? "http://localhost:" + env.getProperty("local.server.port") : base) + path;
    }
}
