package com.ticketing.campaign;

import java.time.Instant;

/**
 * Phát trong transaction dời hoặc xoá một đợt chưa mở; module notification sửa lại các lời nhắc đã đặt.
 *
 * @param opensAt giờ mở mới, null nếu đợt đã bị xoá
 */
public record SaleOpeningChanged(long salePhaseId, long performanceId, Instant opensAt) {
}
