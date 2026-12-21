package com.ticketing.inventory.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Lưới an toàn trả kho cho hold quá hạn (ADR-0003). Chạy lặp tới khi hết lô đầy. */
@Component
class HoldSweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldSweeper.class);

    private final HoldService holds;
    private final InventoryProperties props;

    HoldSweeper(HoldService holds, InventoryProperties props) {
        this.holds = holds;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${ticketing.inventory.sweeper.interval}")
    void sweep() {
        int total = 0;
        int n;
        do {
            n = holds.expireOverdue();
            total += n;
        } while (n == props.sweeper().batchSize());
        if (total > 0) {
            log.info("Expired {} holds", total);
        }
    }
}
