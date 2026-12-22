package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnore;

record Hold(UUID id, long performanceId, long userId, Status status, String idempotencyKey,
        Instant expiresAt, Instant createdAt, List<Item> items) {

    enum Status {
        ACTIVE, CONVERTED, EXPIRED, RELEASED
    }

    /** @param bucketNo bucket đã trừ (v2c), để trả kho về đúng chỗ; null = trừ ở dòng ga_inventory. */
    record Item(Long seatId, Long gaInventoryId, int quantity, @JsonIgnore Integer bucketNo) {
    }

    Hold withItems(List<Item> newItems) {
        return new Hold(id, performanceId, userId, status, idempotencyKey, expiresAt, createdAt, newItems);
    }
}
