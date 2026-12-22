package com.ticketing.campaign;

/** Số vé một user chiếm trong giới hạn của một đợt bán. */
public record Quota(long userId, long salePhaseId, int quantity) {
}
