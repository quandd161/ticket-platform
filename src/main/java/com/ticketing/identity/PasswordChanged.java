package com.ticketing.identity;

import java.time.Instant;

/** Phát trong transaction đổi mật khẩu; module notification báo cho chủ tài khoản. */
public record PasswordChanged(long userId, Instant at) {
}
