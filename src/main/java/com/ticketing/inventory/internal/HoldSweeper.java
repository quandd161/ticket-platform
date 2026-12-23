package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.inventory.HoldExpiryGuard;

/** Lưới an toàn trả kho cho hold quá hạn (ADR-0003). Chạy lặp tới khi hết lô đầy. */
@Component
class HoldSweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldSweeper.class);

    private final Holds holds;
    private final InventoryProperties props;
    private final List<HoldExpiryGuard> guards;
    private final Clock clock;

    HoldSweeper(Holds holds, InventoryProperties props, List<HoldExpiryGuard> guards, Clock clock) {
        this.holds = holds;
        this.props = props;
        this.guards = guards;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${ticketing.inventory.sweeper.interval}")
    void sweep() {
        int total = 0;
        int n;
        do {
            // Hỏi lại ở mỗi lô: có đơn bắt đầu trả tiền trong lúc đang dọn. Lấy giờ trước khi hỏi và dùng chung cho cả hai bước: nếu
            // không, hold hết hạn trong lúc chờ trả lời sẽ bị thu hồi dù đơn của nó đang trả tiền.
            Instant now = clock.instant();
            Collection<UUID> keep = guards.stream().flatMap(g -> g.holdsToKeep(now).stream()).toList();
            n = holds.expireOverdue(now, keep);
            total += n;
        } while (n == props.sweeper().batchSize());
        if (total > 0) {
            log.info("Expired {} holds", total);
        }
    }
}
