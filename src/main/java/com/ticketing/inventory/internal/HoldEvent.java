package com.ticketing.inventory.internal;

import java.util.UUID;

/** Thay đổi kho đã xảy ra ở Redis, chờ ghi vào Postgres. Key Kafka = performanceId, giữ thứ tự cho cả kho lẫn quota. */
record HoldEvent(Type type, UUID holdId, long gaInventoryId, long performanceId, long userId, String idempotencyKey,
        int quantity, long expiresAtMs, long createdAtMs, Long salePhaseId, Integer perUserLimit, Long stockVersion, UUID ticketId) {

    enum Type {
        RESERVED, RELEASED, EXPIRED, CONVERTED,
        /** Một vé đã bán quay lại kho; {@code ticketId} là vé nào, {@code quantity} luôn là 1 */
        RETURNED,
        /** Không phải thay đổi kho: mốc của {@link StockReconciler}, đi sau mọi event đã có để biết khi nào chúng được ghi hết */
        CHECKPOINT
    }

    static HoldEvent checkpoint(long gaInventoryId, long performanceId, long stockVersion) {
        return new HoldEvent(Type.CHECKPOINT, null, gaInventoryId, performanceId, 0, null, 0, 0, 0, null, null, stockVersion, null);
    }

    /** Vé vừa giữ: kèm giới hạn mỗi user để {@link LedgerWriter} kiểm tra lại. */
    static HoldEvent reserved(Hold h, int perUserLimit) {
        return of(Type.RESERVED, h, perUserLimit);
    }

    static HoldEvent of(Type type, Hold h) {
        return of(type, h, null);
    }

    private static HoldEvent of(Type type, Hold h, Integer perUserLimit) {
        Hold.Item item = h.items().getFirst();
        return new HoldEvent(type, h.id(), item.gaInventoryId(), h.performanceId(), h.userId(), h.idempotencyKey(),
                item.quantity(), h.expiresAt().toEpochMilli(), h.createdAt().toEpochMilli(), h.salePhaseId(), perUserLimit, null, null);
    }

    static HoldEvent returned(Hold h, UUID ticketId) {
        return new HoldEvent(Type.RETURNED, h.id(), h.items().getFirst().gaInventoryId(), h.performanceId(), h.userId(), h.idempotencyKey(),
                1, h.expiresAt().toEpochMilli(), h.createdAt().toEpochMilli(), h.salePhaseId(), null, null, ticketId);
    }
}
