package com.ticketing.inventory.internal;

import java.util.UUID;

/** Thay đổi kho đã xảy ra ở Redis, chờ ghi vào Postgres. Key Kafka = performanceId, giữ thứ tự cho cả kho lẫn quota. */
record HoldEvent(Type type, UUID holdId, long gaInventoryId, long performanceId, long userId, String idempotencyKey,
        int quantity, long expiresAtMs, long createdAtMs, Long salePhaseId, Integer perUserLimit) {

    enum Type {
        RESERVED, RELEASED, EXPIRED, CONVERTED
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
                item.quantity(), h.expiresAt().toEpochMilli(), h.createdAt().toEpochMilli(), h.salePhaseId(), perUserLimit);
    }
}
