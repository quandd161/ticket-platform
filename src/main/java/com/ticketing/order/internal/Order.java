package com.ticketing.order.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

record Order(UUID id, long userId, long performanceId, Long salePhaseId, UUID holdId, Status status, long totalAmount,
        String currency, String idempotencyKey, Instant expiresAt, List<Item> items) {

    /**
     * RESERVED → PAYMENT_PROCESSING → PAID → TICKET_ISSUED (P6). Nhánh phụ: PAYMENT_PROCESSING ⇄ PAYMENT_FAILED;
     * RESERVED | PAYMENT_FAILED → CANCELLED; mọi trạng thái chưa trả tiền → EXPIRED. PENDING dành cho saga ở P5.
     */
    enum Status {
        PENDING, RESERVED, PAYMENT_PROCESSING, PAID, TICKET_ISSUED, EXPIRED, CANCELLED, PAYMENT_FAILED, REFUNDED
    }

    /** Đúng một trong {@code seatId} và {@code gaInventoryId} khác null. */
    record Item(Long seatId, Long gaInventoryId, long priceZoneId, long unitPrice, int quantity) {
    }
}
