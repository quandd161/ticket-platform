package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

record Hold(UUID id, long performanceId, long userId, Status status, String idempotencyKey,
        Instant expiresAt, Instant createdAt, List<Item> items) {

    enum Status {
        ACTIVE, CONVERTED, EXPIRED, RELEASED
    }

    record Item(Long seatId, Long gaInventoryId, int quantity) {
    }

    Hold withItems(List<Item> newItems) {
        return new Hold(id, performanceId, userId, status, idempotencyKey, expiresAt, createdAt, newItems);
    }
}
