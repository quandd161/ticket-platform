package com.ticketing.transfer.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param closesBefore ngừng đổi chủ trước giờ diễn chừng này: máy quét ở cổng tải danh sách mã đã chết sau giờ đó, như chợ bán lại (ADR-0022) */
@ConfigurationProperties("ticketing.transfer")
record TransferProperties(Duration closesBefore) {
}
