package com.ticketing.inventory;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Vé của một hold đã vào checkout. {@code orderId}: id duy nhất đơn của hold này được dùng. {@code heldAt}: giá tính theo giờ này. */
public record HeldTickets(UUID holdId, UUID orderId, long performanceId, Long salePhaseId, Instant heldAt, Instant expiresAt, List<Item> items) {

    /** Đúng một trong {@code seatId} (ghế) và {@code gaInventoryId} (vé đứng) khác null. */
    public record Item(Long seatId, Long gaInventoryId, long priceZoneId, int quantity) {
    }
}
