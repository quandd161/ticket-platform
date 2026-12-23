package com.ticketing.pricing.internal;

import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.RedisKafkaContainers;

/** v3: giờ giữ vé lấy từ Redis, vì lúc checkout hold có thể chưa vào Postgres. */
@Import(RedisKafkaContainers.class)
@TestPropertySource(properties = { "ticketing.inventory.ga-strategy=V3_REDIS_KAFKA", "ticketing.inventory.reconcile-interval=1h" })
class RedisPricingFlowTests extends PricingFlowTests {
}
