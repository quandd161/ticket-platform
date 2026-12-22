package com.ticketing.shared;

import java.net.URI;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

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
     * và (sau này) retry có backoff.
     */
    @ExceptionHandler({ DataAccessResourceFailureException.class, QueryTimeoutException.class, CannotCreateTransactionException.class })
    ProblemDetail overloaded(RuntimeException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Data store unavailable or connection pool exhausted");
        pd.setType(URI.create(TYPE_PREFIX + "overloaded"));
        pd.setTitle("overloaded");
        return pd;
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ProblemDetail missingHeader(MissingRequestHeaderException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
        pd.setType(URI.create(TYPE_PREFIX + "missing-header"));
        pd.setTitle("missing-header");
        return pd;
    }
}
