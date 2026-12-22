package com.ticketing.campaign;

import java.time.Instant;

import org.springframework.http.HttpStatus;

import com.ticketing.shared.BusinessException;

/** Đợt bán. Mở trong nửa khoảng [startsAt, endsAt). */
public record SalePhase(long id, Kind kind, Instant startsAt, Instant endsAt, int perUserLimit) {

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
