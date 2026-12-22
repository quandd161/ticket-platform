package com.ticketing.order.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param paymentGrace vé của đơn đang chờ tiền về được giữ thêm chừng này sau hạn của đơn (ADR-0003 §6) */
@ConfigurationProperties("ticketing.order")
record OrderProperties(Duration paymentGrace, Duration sweeperInterval, int sweeperBatchSize) {
}
