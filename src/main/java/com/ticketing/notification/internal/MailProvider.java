package com.ticketing.notification.internal;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.springframework.core.env.Environment;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import io.micrometer.observation.ObservationRegistry;

/** Gọi nhà cung cấp email. Khoá idempotency là id của thông báo, nên không rõ kết quả thì cứ gửi lại. */
@Component
class MailProvider {

    /** @param error null = đã nhận */
    record Result(boolean retryable, String error) {
        static final Result SENT = new Result(false, null);
    }

    private final NotificationProperties props;
    private final Environment env;
    private final RestClient http;

    MailProvider(NotificationProperties props, Environment env, ObservationRegistry observations) {
        this.props = props;
        this.env = env;
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(1)).build());
        requests.setReadTimeout(props.providerTimeout());
        this.http = RestClient.builder().observationRegistry(observations).requestFactory(requests).build();
    }

    Result send(UUID messageId, String recipient, String subject, String body) {
        String base = props.providerUrl();
        String url = (base == null || base.isBlank() ? "http://localhost:" + env.getProperty("local.server.port") : base) + "/mock-mail/messages";
        try {
            http.post().uri(url).header("Idempotency-Key", messageId.toString())
                    .body(Map.of("to", recipient, "subject", subject, "body", body)).retrieve().toBodilessEntity();
            return Result.SENT;
        } catch (HttpClientErrorException e) {
            // 4xx là lỗi của chính thư này, gửi lại cũng vậy; trừ 429 (gửi quá nhanh) và 408
            int status = e.getStatusCode().value();
            return new Result(status == 429 || status == 408, "HTTP " + status);
        } catch (RestClientException e) {
            return new Result(true, e.getClass().getSimpleName());
        }
    }
}
