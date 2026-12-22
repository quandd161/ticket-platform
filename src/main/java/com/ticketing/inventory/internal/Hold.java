package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnore;

/** @param salePhaseId đợt bán đã tính quota; null = hold tạo trước khi có module campaign, không chiếm quota. */
record Hold(UUID id, long performanceId, long userId, Long salePhaseId, Status status, String idempotencyKey,
        Instant expiresAt, Instant createdAt, List<Item> items) {

    enum Status {
        ACTIVE, CONVERTED, EXPIRED, RELEASED
    }

    /** @param bucketNo bucket đã trừ (v2c), để trả kho về đúng chỗ; null = trừ ở dòng ga_inventory. */
    record Item(Long seatId, Long gaInventoryId, int quantity, @JsonIgnore Integer bucketNo) {
    }

    boolean seated() {
        return items.stream().anyMatch(i -> i.seatId() != null);
    }

    List<Long> seatIds() {
        return items.stream().map(Item::seatId).filter(Objects::nonNull).toList();
    }

    int quantity() {
        return items.stream().mapToInt(Item::quantity).sum();
    }

    Hold withItems(List<Item> newItems) {
        return new Hold(id, performanceId, userId, salePhaseId, status, idempotencyKey, expiresAt, createdAt, newItems);
    }
}
