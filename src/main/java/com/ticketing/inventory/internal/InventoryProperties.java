package com.ticketing.inventory.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ticketing.inventory")
public record InventoryProperties(GaStrategy gaStrategy, Duration holdTtl, Sweeper sweeper) {

    public enum GaStrategy {
        /** Đọc rồi ghi giá trị tuyệt đối — lost update, cố ý tái hiện oversell. */
        V0_NAIVE
    }

    public record Sweeper(Duration interval, int batchSize) {
    }
}
