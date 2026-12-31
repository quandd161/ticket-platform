package com.ticketing.campaign;

import java.time.Instant;

import org.springframework.http.HttpStatus;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ticketing.shared.BusinessException;

/**
 * Đợt bán. Mở trong nửa khoảng [startsAt, endsAt).
 *
 * @param earliestEnd giờ đóng sớm nhất mà đợt từng có trước lần đổi gần nhất, tính từ lúc mở. null = giờ đóng chưa đổi lần nào từ lúc mở
 */
public record SalePhase(long id, Kind kind, Instant startsAt, Instant endsAt, int perUserLimit,
        @JsonInclude(JsonInclude.Include.NON_NULL) Instant earliestEnd) {

    public SalePhase(long id, Kind kind, Instant startsAt, Instant endsAt, int perUserLimit) {
        this(id, kind, startsAt, endsAt, perUserLimit, null);
    }

    public enum Kind {
        /** Ai nhập đúng mã thì được mua. */
        PRESALE,
        /** Đăng ký trước, bốc thăm, chỉ người trúng được mua. */
        VERIFIED_FAN,
        GENERAL
    }

    public boolean isOpenAt(Instant at) {
        return !at.isBefore(startsAt) && at.isBefore(endsAt);
    }

    public BusinessException limitExceeded() {
        return new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "limit-exceeded",
                "Limit is " + perUserLimit + " tickets per user in this sale phase");
    }
}
