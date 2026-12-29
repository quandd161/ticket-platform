package com.ticketing.inventory.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ticketing.inventory")
public record InventoryProperties(GaStrategy gaStrategy, int gaBuckets, Duration holdTtl, Sweeper sweeper) {

    /** Số bucket khi khởi tạo kho vé đứng mới. Chỉ áp dụng khi chiến lược dùng bucket; ngược lại luôn 1 dòng. */
    public int bucketsForNewGa() {
        return gaStrategy.bucketed() ? Math.max(1, gaBuckets) : 1;
    }

    public enum GaStrategy {
        /** Đọc rồi ghi giá trị tuyệt đối — lost update, cố ý tái hiện oversell. */
        V0_NAIVE,
        /** Khoá dòng bằng SELECT ... FOR UPDATE, kiểm tra trong Java, rồi trừ. Đúng, 2 round-trip. */
        V1_SELECT_FOR_UPDATE,
        /** Một câu UPDATE ... WHERE available >= :q — kiểm tra và trừ nguyên tử. Đúng, 1 round-trip. */
        V2_CONDITIONAL_UPDATE,
        /** Như v2 nhưng trừ kho là câu cuối trước COMMIT → giữ lock dòng nóng ngắn nhất có thể. */
        V2B_LOCK_LATE,
        /** v2b + đọc available (không lock, ngoài transaction) để từ chối ngay khi chắc chắn hết vé. */
        V2B_LOCK_LATE_PRECHECK,
        /** Mặc định. v2b+precheck, nhưng UPDATE kho và COMMIT đi chung một lượt gửi: khoá dòng nóng không chờ app. Xem {@link CommitTogetherGaReservation}. */
        V2B_COMMIT_TOGETHER,
        /**
         * v2b+precheck trên kho chia thành {@code ga-buckets} dòng: chọn ngẫu nhiên một bucket còn vé
         * trước khi mở transaction, rồi chỉ UPDATE đúng dòng đó. Vé lẻ nằm rải ở nhiều bucket được gom lại khi cần.
         */
        V2C_BUCKETED,
        /** Redis Lua là cổng trừ kho; event qua Kafka, worker ghi Postgres theo lô. Xem {@link RedisHoldService}. */
        V3_REDIS_KAFKA;

        public boolean bucketed() {
            return this == V2C_BUCKETED;
        }
    }

    public record Sweeper(Duration interval, int batchSize) {
    }
}
