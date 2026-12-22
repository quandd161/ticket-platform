package com.ticketing.inventory.internal;

import java.util.UUID;

/** Thay đổi kho đã xảy ra ở Redis, chờ ghi vào Postgres. Key Kafka = performanceId, giữ thứ tự cho cả kho lẫn quota. */
record HoldEvent(Type type, UUID holdId, long gaInventoryId, long performanceId, long userId, String idempotencyKey,
        int quantity, long expiresAtMs, long createdAtMs, Long salePhaseId) {

    enum Type {
        RESERVED, RELEASED, EXPIRED, CONVERTED
    }

    static HoldEvent of(Type type, Hold h) {
        Hold.Item item = h.items().getFirst();
        return new HoldEvent(type, h.id(), item.gaInventoryId(), h.performanceId(), h.userId(), h.idempotencyKey(),
                item.quantity(), h.expiresAt().toEpochMilli(), h.createdAt().toEpochMilli(), h.salePhaseId());
    }
}
