package com.ticketing.campaign.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** @param maxAccountsPerDevice nhiều tài khoản hơn trên một thiết bị thì tất cả bị loại khỏi bốc thăm */
@ConfigurationProperties("ticketing.campaign")
record CampaignProperties(Duration lotteryInterval, int maxAccountsPerDevice) {
}
