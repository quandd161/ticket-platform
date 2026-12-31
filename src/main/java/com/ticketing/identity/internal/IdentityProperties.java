package com.ticketing.identity.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param trustUserHeader tin {@code X-User-Id} do client gửi khi không có token, và không kiểm tra quyền admin
 * @param twoFactorKey    mã hoá khoá của ứng dụng xác thực trong DB. Đổi nó thì mọi người phải cài lại đăng nhập hai lớp
 * @param adminEmail      tài khoản đã xác minh có email này thành admin khi đăng nhập. Rỗng = không ai
 */
@ConfigurationProperties("ticketing.identity")
record IdentityProperties(String jwtSecret, String twoFactorKey, Duration tokenTtl, boolean trustUserHeader, String adminEmail, Duration endedSessionsRefresh) {
}
