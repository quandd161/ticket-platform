package com.ticketing.payment.internal;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Chạy trên nhiều instance cùng lúc vẫn an toàn: mọi bước đều idempotent, chỉ tốn thêm lời gọi sang cổng. */
@Component
class PaymentJobs {

    private final PaymentService payments;
    private final StatementCheck statement;

    PaymentJobs(PaymentService payments, StatementCheck statement) {
        this.payments = payments;
        this.statement = statement;
    }

    @Scheduled(initialDelayString = "${ticketing.payment.job-interval}", fixedDelayString = "${ticketing.payment.job-interval}")
    void reconcile() {
        payments.reconcile();
    }

    @Scheduled(initialDelayString = "${ticketing.payment.job-interval}", fixedDelayString = "${ticketing.payment.job-interval}")
    void refund() {
        payments.refundPending();
    }

    @Scheduled(initialDelayString = "${ticketing.payment.job-interval}", fixedDelayString = "${ticketing.payment.job-interval}")
    void sendRefunds() {
        payments.sendRefunds();
    }

    @Scheduled(initialDelayString = "5m", fixedDelayString = "${ticketing.payment.statement-interval}")
    void checkStatement() {
        statement.scheduled();
    }
}
