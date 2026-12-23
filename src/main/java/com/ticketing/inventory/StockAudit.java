package com.ticketing.inventory;

import java.util.List;

/** Kết quả kiểm tra invariant của riêng inventory cho một suất diễn. Chỉ dùng cho dev/load test. */
public record StockAudit(List<Ga> ga, Seats seats, long overdueActiveHolds, long quotaViolations, List<Redis> redis) {

    public record Ga(long gaInventoryId, int total, int available, int held, int sold, int oversold, boolean ok) {
    }

    /** @param mismatches ghế và hold không khớp nhau: hai hold cùng giữ một ghế, ghế bị giữ mà không có hold, bán sai đơn... */
    public record Seats(int total, int available, int held, int sold, long mismatches) {
    }

    /** Invariant #5. {@code unsettled > 0}: DB chưa bắt kịp, chưa kết luận được. */
    public record Redis(long gaInventoryId, int redisAvailable, int dbAvailable, int unsettled, boolean ok) {
    }

    public boolean ok() {
        return ga.stream().allMatch(Ga::ok) && seats.mismatches() == 0 && overdueActiveHolds == 0 && quotaViolations == 0
                && redis.stream().allMatch(Redis::ok);
    }
}
