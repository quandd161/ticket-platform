package com.ticketing.shared;

import java.net.URI;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisLoadingException;

@RestControllerAdvice
class ProblemHandler {

    static final String TYPE_PREFIX = "https://ticketing.local/problems/";

    @ExceptionHandler(BusinessException.class)
    ProblemDetail business(BusinessException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(e.status(), e.getMessage());
        pd.setType(URI.create(TYPE_PREFIX + e.type()));
        pd.setTitle(e.type());
        e.properties().forEach(pd::setProperty);
        return pd;
    }

    /**
     * Hết connection DB (Hikari timeout), hoặc Redis không trả lời (v3) = quá tải, không phải lỗi logic → 503 để client/k6 phân biệt
     * và (sau này) retry có backoff. Redis vừa khởi động lại, đang nạp dữ liệu, cũng vậy: Spring bọc nó trong RedisSystemException
     * nhưng handler khớp theo cả cause. Các RedisSystemException khác (vd. lỗi script Lua) vẫn là 500.
     * TransactionSystemException là COMMIT hay ROLLBACK không tới nơi: đứt kết nối, hoặc Postgres đã huỷ transaction vì app treo quá lâu (ADR-0021).
     */
    @ExceptionHandler({ DataAccessResourceFailureException.class, QueryTimeoutException.class, CannotCreateTransactionException.class,
            TransactionSystemException.class, RedisLoadingException.class })
    ProblemDetail overloaded(RuntimeException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Data store unavailable or connection pool exhausted");
        pd.setType(URI.create(TYPE_PREFIX + "overloaded"));
        pd.setTitle("overloaded");
        return pd;
    }

    /** Redis đầy ({@code maxmemory}, ADR-0027): chưa ghi gì, client gửi lại được. Lỗi lệnh khác là lỗi của ta: ném lại để thành 500. */
    @ExceptionHandler(RedisCommandExecutionException.class)
    ProblemDetail redisRefused(RedisCommandExecutionException e) {
        if (e.getMessage() == null || !e.getMessage().startsWith("OOM ")) {
            throw e;
        }
        return overloaded(e);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ProblemDetail missingHeader(MissingRequestHeaderException e) {
        if ("X-User-Id".equals(e.getHeaderName())) { // do identity gắn vào từ token
            return business(BusinessException.unauthenticated("Sign in first"));
        }
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
        pd.setType(URI.create(TYPE_PREFIX + "missing-header"));
        pd.setTitle("missing-header");
        return pd;
    }
}
