package com.ticketing.inventory.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param precheck          đọc trạng thái ghế (không lock, ngoài transaction) để từ chối sớm
 * @param avoidOrphans      không để lại một ghế trống lẻ loi giữa các ghế đã bán (ADR-0012 mục 9)
 * @param availabilityCache tuổi tối đa của ảnh chụp trạng thái ghế dùng chung giữa các request; 0 = luôn đọc DB
 * @param streamInterval    chu kỳ đẩy thay đổi cho người đang xem
 * @param maxViewers        số kết nối xem trực tiếp tối đa của một instance
 */
@ConfigurationProperties("ticketing.inventory.seats")
public record SeatProperties(Strategy strategy, boolean precheck, boolean avoidOrphans, int maxPerHold, Duration availabilityCache,
        Duration streamInterval, int maxViewers) {

    /** Cả ba đều đúng, chỉ khác cách chờ nhau. */
    public enum Strategy {
        /** Khoá các ghế còn trống theo thứ tự id, rồi UPDATE. Hai round-trip. */
        SELECT_FOR_UPDATE,
        /** Một câu UPDATE ... WHERE status = 'AVAILABLE'. Vẫn chờ request đang giữ lock của ghế (ADR-0003). */
        CONDITIONAL_UPDATE,
        /** Ghế đang bị request khác khoá thì coi như đã mất, không chờ. Có thể từ chối oan nếu request kia rollback. */
        SKIP_LOCKED
    }
}
