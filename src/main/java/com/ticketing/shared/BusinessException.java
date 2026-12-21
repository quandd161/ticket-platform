package com.ticketing.shared;

import org.springframework.http.HttpStatus;

/**
 * Lỗi nghiệp vụ có mã ổn định ({@code type}) để client/k6 phân loại. Xem docs/design/02-api.md.
 */
public class BusinessException extends RuntimeException {

    private final HttpStatus status;
    private final String type;

    public BusinessException(HttpStatus status, String type, String detail) {
        super(detail);
        this.status = status;
        this.type = type;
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

    public static BusinessException invalid(String detail) {
        return new BusinessException(HttpStatus.BAD_REQUEST, "invalid-request", detail);
    }
}
