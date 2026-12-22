package com.ticketing.shared;

import java.util.Map;

import org.springframework.http.HttpStatus;

/**
 * Lỗi nghiệp vụ có mã ổn định ({@code type}) để client/k6 phân loại. Xem docs/design/02-api.md.
 */
public class BusinessException extends RuntimeException {

    private final HttpStatus status;
    private final String type;
    private final transient Map<String, Object> properties;

    public BusinessException(HttpStatus status, String type, String detail) {
        this(status, type, detail, Map.of());
    }

    /** @param properties trường thêm vào body lỗi, ví dụ các ghế đã mất */
    public BusinessException(HttpStatus status, String type, String detail, Map<String, Object> properties) {
        super(detail);
        this.status = status;
        this.type = type;
        this.properties = properties;
    }

    public Map<String, Object> properties() {
        return properties;
    }

    public HttpStatus status() {
        return status;
    }

    public String type() {
        return type;
    }

    public static BusinessException notFound(String what, Object id) {
        return new BusinessException(HttpStatus.NOT_FOUND, "not-found", what + " " + id + " not found");
    }

    public static BusinessException unauthenticated(String detail) {
        return new BusinessException(HttpStatus.UNAUTHORIZED, "unauthenticated", detail);
    }

    public static BusinessException invalid(String detail) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "invalid-request", detail);
    }
}
