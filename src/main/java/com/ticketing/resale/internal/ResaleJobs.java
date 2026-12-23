package com.ticketing.resale.internal;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ResaleJobs {

    private final ResaleService resale;
    private final PayoutService payouts;

    ResaleJobs(ResaleService resale, PayoutService payouts) {
        this.resale = resale;
        this.payouts = payouts;
    }

    @Scheduled(fixedDelayString = "${ticketing.resale.sweeper-interval}")
    void expireOverdue() {
        resale.expireOverdue();
    }

    @Scheduled(initialDelayString = "${ticketing.resale.payout-interval}", fixedDelayString = "${ticketing.resale.payout-interval}")
    void payDue() {
        payouts.payDue();
    }
}
