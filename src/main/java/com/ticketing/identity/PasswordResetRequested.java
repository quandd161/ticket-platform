package com.ticketing.identity;

import java.time.Instant;

/** Phát trong transaction tạo mã; module notification gửi mã đi. */
public record PasswordResetRequested(long userId, String code, Instant at, Instant expiresAt) {

    @Override
    public String toString() {
        return "PasswordResetRequested[" + userId + "]"; // ai có mã là đổi được mật khẩu
    }
}
