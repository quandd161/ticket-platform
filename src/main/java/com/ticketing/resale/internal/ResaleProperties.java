package com.ticketing.resale.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param closesBefore chợ đóng trước giờ diễn chừng này, để mọi lần đổi chủ xong trước khi cổng mở (ADR-0022)
 * @param reserveTtl   người mua có chừng này thời gian để trả tiền
 * @param paymentGrace tiền về trễ chừng này sau hạn vẫn được nhận. Phải lớn hơn payment.reconcile-after + payment.job-interval
 * @param feePercent   phí thu của người bán
 * @param maxPerBuyer  số vé mua lại tối đa mỗi người ở một suất diễn, tính cả vé đang giữ
 * @param payoutDelay  trả tiền cho người bán sau giờ diễn chừng này
 */
@ConfigurationProperties("ticketing.resale")
record ResaleProperties(Duration closesBefore, Duration reserveTtl, Duration paymentGrace, int feePercent, int maxPerBuyer, Duration payoutDelay,
        int jobBatchSize) {

    ResaleProperties {
        if (feePercent < 0 || feePercent > 100) {
            throw new IllegalArgumentException("ticketing.resale.fee-percent must be between 0 and 100");
        }
    }
}
