package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ticketing.inventory.HoldExpiryGuard;

class HoldSweeperTests {

    /** Hỏi core mất 3 giây: hold hết hạn trong 3 giây đó chưa được hỏi tới, nên chưa được thu hồi ở lượt này. */
    @Test
    void sweepsAsOfTheMomentItAskedWhichHoldsToKeep() {
        Instant start = Instant.parse("2026-12-22T10:00:00Z");
        Instant[] now = { start };
        Clock clock = new Clock() {
            @Override
            public Instant instant() {
                return now[0];
            }

            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }
        };
        List<Instant> asked = new ArrayList<>();
        List<Instant> swept = new ArrayList<>();
        HoldExpiryGuard slow = at -> {
            asked.add(at);
            now[0] = now[0].plusSeconds(3);
            return List.of();
        };
        Holds holds = mock(Holds.class);
        when(holds.expireOverdue(any(), any())).thenAnswer(call -> {
            swept.add(call.getArgument(0));
            return swept.size() == 1 ? 10 : 0; // lô đầu đầy → hỏi và dọn tiếp
        });

        var props = new InventoryProperties(null, 1, Duration.ofMinutes(10), new InventoryProperties.Sweeper(Duration.ofSeconds(5), 10));
        new HoldSweeper(holds, props, List.of(slow), clock).sweep();

        assertThat(asked).containsExactly(start, start.plusSeconds(3));
        assertThat(swept).isEqualTo(asked);
    }
}
