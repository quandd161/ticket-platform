package com.ticketing.changes.internal;

import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.ticketing.RedisKafkaContainers;

/** v3: vé trả lại về Redis trước, rồi mới vào sổ. */
@Import(RedisKafkaContainers.class)
@TestPropertySource(properties = { "ticketing.inventory.ga-strategy=V3_REDIS_KAFKA", "ticketing.inventory.reconcile-interval=1h" })
class RedisShowChangeTests extends ShowChangeFlowTests {
}
