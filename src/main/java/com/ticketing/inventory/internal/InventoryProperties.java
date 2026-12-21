package com.ticketing.inventory.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ticketing.inventory")
public record InventoryProperties(GaStrategy gaStrategy, Duration holdTtl, Sweeper sweeper) {

    public enum GaStrategy {
        /** Đọc rồi ghi giá trị tuyệt đối — lost update, cố ý tái hiện oversell. */
        V0_NAIVE,
        /** Khoá dòng bằng SELECT ... FOR UPDATE, kiểm tra trong Java, rồi trừ. Đúng, 2 round-trip. */
        V1_SELECT_FOR_UPDATE,
        /** Một câu UPDATE ... WHERE available >= :q — kiểm tra và trừ nguyên tử. Đúng, 1 round-trip. */
        V2_CONDITIONAL_UPDATE
    }

    public record Sweeper(Duration interval, int batchSize) {
    }
}
