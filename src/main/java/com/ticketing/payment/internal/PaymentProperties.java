package com.ticketing.payment.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param gatewayUrl     bỏ trống = cổng giả lập trong chính app này
 * @param gatewayTimeout thời gian chờ một lời gọi sang cổng
 * @param webhookUrl     địa chỉ cổng gửi kết quả về, đi kèm từng giao dịch; bỏ trống = cổng tự gửi về chính app này
 * @param webhookSecret  khoá HMAC chung với cổng
 * @param reconcileAfter payment chưa có kết quả lâu hơn chừng này thì chủ động hỏi cổng
 * @param jobInterval    chu kỳ của job đối soát và job hoàn tiền
 * @param jobConcurrency số lời gọi sang cổng cùng lúc của mỗi job
 */
@ConfigurationProperties("ticketing.payment")
public record PaymentProperties(String gatewayUrl, Duration gatewayTimeout, String webhookUrl, String webhookSecret, Duration reconcileAfter,
        Duration jobInterval, int jobBatchSize, int jobConcurrency) {
}
