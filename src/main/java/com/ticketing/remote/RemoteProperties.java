package com.ticketing.remote;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param token   khoá chung cho {@code /internal/**}
 * @param timeout chờ service khác trả lời tối đa chừng này
 */
@ConfigurationProperties("ticketing.remote")
public record RemoteProperties(String coreUrl, String inventoryUrl, String queueUrl, String token, Duration timeout) {
}
