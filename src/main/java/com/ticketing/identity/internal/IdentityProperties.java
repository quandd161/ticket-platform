package com.ticketing.identity.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param trustUserHeader tin {@code X-User-Id} do client gửi khi không có token, và không kiểm tra quyền admin */
@ConfigurationProperties("ticketing.identity")
record IdentityProperties(String jwtSecret, Duration tokenTtl, boolean trustUserHeader) {
}
