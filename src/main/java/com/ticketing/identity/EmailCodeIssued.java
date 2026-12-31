package com.ticketing.identity;

import java.time.Instant;

/**
 * Cần gửi mã này tới email của tài khoản. {@code notification} nghe, trong transaction đang tạo mã: {@code identity} không gọi nó được vì nó đã phụ thuộc
 * {@code identity}.
 */
public record EmailCodeIssued(long userId, String code, Instant issuedAt, Instant expiresAt) {
}
