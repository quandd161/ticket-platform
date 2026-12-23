package com.ticketing.inventory.internal;

/**
 * Số vé một user chiếm trong giới hạn của một đợt bán.
 *
 * @param limit giới hạn mỗi user của đợt; chỉ dùng khi chiếm, không dùng khi trả lại
 */
record Quota(long userId, long salePhaseId, int quantity, int limit) {

    static Quota toGiveBack(long userId, long salePhaseId, int quantity) {
        return new Quota(userId, salePhaseId, quantity, 0);
    }
}
