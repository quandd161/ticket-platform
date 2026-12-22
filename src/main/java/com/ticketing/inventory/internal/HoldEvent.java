package com.ticketing.inventory.internal;

import java.util.UUID;

/** Thay đổi kho đã xảy ra ở Redis, chờ ghi vào Postgres. Key Kafka = gaInventoryId để giữ thứ tự trong một kho. */
record HoldEvent(Type type, UUID holdId, long gaInventoryId, long performanceId, long userId, String idempotencyKey,
        int quantity, long expiresAtMs, long createdAtMs) {

    enum Type {
        RESERVED, RELEASED, EXPIRED
    }

    static HoldEvent of(Type type, Hold h) {
        Hold.Item item = h.items().getFirst();
        return new HoldEvent(type, h.id(), item.gaInventoryId(), h.performanceId(), h.userId(), h.idempotencyKey(),
                item.quantity(), h.expiresAt().toEpochMilli(), h.createdAt().toEpochMilli());
    }
}
