package com.ticketing.order.internal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class OrderSweeper {

    private static final Logger log = LoggerFactory.getLogger(OrderSweeper.class);

    private final OrderService orders;

    OrderSweeper(OrderService orders) {
        this.orders = orders;
    }

    @Scheduled(fixedDelayString = "${ticketing.order.sweeper-interval}")
    void sweep() {
        int n = orders.expireOverdue();
        if (n > 0) {
            log.info("Expired {} orders", n);
        }
        int resent = orders.resendUnanswered();
        if (resent > 0) {
            log.warn("Asked inventory again about {} paid orders", resent);
        }
    }
}
