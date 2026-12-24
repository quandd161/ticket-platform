package com.ticketing.payment.internal;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
                return Optional.ofNullable(http.get().uri(url("/mock-gateway/payouts?merchantRef=" + merchantRef)).retrieve().body(Payout.class));
            } catch (HttpClientErrorException.NotFound e) {
                return Optional.empty();
            }
        });
    }

    /** Mọi khoản đã đổi chủ, tạo ở cổng trong [from, to), theo giờ tạo. Trạng thái là của lúc hỏi. */
    List<StatementLine> statement(StatementType type, Instant from, Instant to, UUID after, int limit) {
        String query = "/mock-gateway/statement?type=%s&from=%s&to=%s&limit=%d%s".formatted(type, from, to, limit, after == null ? "" : "&after=" + after);
        return call(() -> http.get().uri(url(query)).retrieve().body(StatementPage.class).lines());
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
