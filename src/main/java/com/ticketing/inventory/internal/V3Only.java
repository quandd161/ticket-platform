package com.ticketing.inventory.internal;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** Bean chỉ tồn tại khi chiến lược là v3, để v0–v2c không cần Redis/Kafka. */
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnProperty(name = "ticketing.inventory.ga-strategy", havingValue = "V3_REDIS_KAFKA")
@interface V3Only {
}
