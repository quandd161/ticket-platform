package com.ticketing.remote;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Function;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import com.ticketing.shared.BusinessException;

import io.micrometer.observation.ObservationRegistry;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Gọi API nội bộ của một service khác. Lỗi nghiệp vụ được dựng lại y nguyên; không gọi được hoặc quá giờ thành {@code 503}. Không tự thử
 * lại: client bên ngoài đã thử lại với cùng Idempotency-Key, thêm một tầng nữa chỉ nhân tải lên lúc đang nghẽn.
 */
public final class ServiceClient {

    private final String name;
    private final JsonMapper json;
    private final RestClient http;

    public ServiceClient(String name, String baseUrl, RemoteProperties props, JsonMapper json, ObservationRegistry observations) {
        this.name = name;
        this.json = json;
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(1)).build());
        requests.setReadTimeout(props.timeout());
        this.http = RestClient.builder().observationRegistry(observations).requestFactory(requests).baseUrl(baseUrl)
                .defaultHeader(InternalAccess.HEADER, props.token())
                .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> {
                    throw problem(response);
                }).build();
    }

    public <T> T get(ParameterizedTypeReference<T> type, String path, Object... vars) {
        return call(http -> http.get().uri(path, vars).retrieve().body(type));
    }

    public <T> T get(Class<T> type, String path, Object... vars) {
        return get(ParameterizedTypeReference.forType(type), path, vars);
    }

    public <T> T post(Class<T> type, String path, Object body, Object... vars) {
        return call(http -> http.post().uri(path, vars).body(body).retrieve().body(type));
    }

    public void delete(String path, Object... vars) {
        call(http -> http.delete().uri(path, vars).retrieve().toBodilessEntity());
    }

    private <T> T call(Function<RestClient, T> request) {
        try {
            return request.apply(http);
        } catch (ResourceAccessException e) {
            throw unavailable();
        }
    }

    private BusinessException problem(ClientHttpResponse response) throws IOException {
        HttpStatus status = HttpStatus.resolve(response.getStatusCode().value());
        try {
            JsonNode body = json.readTree(response.getBody());
            if (status != null && body != null && body.hasNonNull("title")) {
                return new BusinessException(status, body.get("title").asString(), body.path("detail").asString(""));
            }
        } catch (JacksonException e) {
            // không phải problem+json: coi như service hỏng
        }
        return unavailable();
    }

    private BusinessException unavailable() {
        return new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "service-unavailable", "The " + name + " service did not answer, retry shortly");
    }
}
