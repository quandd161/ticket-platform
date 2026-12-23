package com.ticketing.pricing.internal;

import java.time.Duration;
import java.time.Instant;

/**
 * Giữ tốc độ bán sao cho vừa hết vé lúc {@code sellOutBy}.
 *
 * @param maxStepPercent mỗi lần đổi giá tối đa chừng này phần trăm
 * @param lastRunAt      mốc đo tốc độ bán; {@code lastSold} là số vé đã có người mua lúc đó
 */
record PricingRule(long priceZoneId, long performanceId, int capacity, long minPrice, long maxPrice, int maxStepPercent, int intervalSeconds, Instant sellOutBy,
        Instant lastRunAt, long lastSold) {

    /** Tốc độ bán lệch ít hơn chừng này thì coi như đúng nhịp, để giá không nhúc nhích vì nhiễu. */
    private static final double DEAD_BAND = 0.1;
    private static final long ROUND_TO = 1_000;

    /** @param pace tốc độ bán so với tốc độ cần có: 1 = vừa đủ, 2 = nhanh gấp đôi */
    record Decision(long price, double pace) {
    }

    /**
     * So tốc độ vừa bán với tốc độ cần có <i>từ giờ</i> để hết vé đúng hạn. Không so tổng số vé đã bán với kế hoạch: độ lệch đó đã cộng dồn từ trước, nên giá
     * cứ tăng mãi sau khi tốc độ đã đúng rồi vọt quá xa (docs/benchmarks/2026-12-23-dynamic-pricing.md).
     */
    Decision decide(long price, long sold, Instant now) {
        double elapsed = Duration.between(lastRunAt, now).toMillis();
        double left = Duration.between(now, sellOutBy).toMillis();
        double needed = (capacity - sold) / left;
        double pace = Math.max(0, sold - lastSold) / elapsed / needed;
        double off = Math.clamp(pace - 1, -1, 1);
        if (Math.abs(off) < DEAD_BAND) {
            return new Decision(price, pace);
        }
        long next = Math.round(price * (1 + off * maxStepPercent / 100) / ROUND_TO) * ROUND_TO;
        return new Decision(Math.clamp(next, minPrice, maxPrice), pace);
    }

    boolean canDecide(long sold, Instant now) {
        return sold < capacity && now.isBefore(sellOutBy) && now.isAfter(lastRunAt);
    }
}
