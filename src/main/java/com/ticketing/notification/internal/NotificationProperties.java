package com.ticketing.notification.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param providerUrl     bỏ trống = nhà cung cấp giả lập trong chính app này
 * @param ratePerSecond   giới hạn của nhà cung cấp, tính cho mỗi instance
 * @param lease           gửi mà không biết kết quả (app chết giữa chừng) thì sau chừng này được gửi lại
 * @param reminderLead    nhắc trước giờ mở bán chừng này
 * @param restockBatch    mỗi vòng báo cho tối đa chừng này người có vé trả lại, ai đăng ký trước được báo trước
 * @param keepFor         thư đã xong thì xoá sau chừng này
 */
@ConfigurationProperties("ticketing.notification")
record NotificationProperties(String providerUrl, Duration providerTimeout, int ratePerSecond, int concurrency, int maxAttempts,
        Duration lease, Duration interval, Duration reminderLead, Duration restockInterval, int restockBatch,
        Duration keepFor, Duration cleanupInterval) {
}
