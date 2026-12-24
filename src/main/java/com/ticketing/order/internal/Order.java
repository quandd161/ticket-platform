package com.ticketing.order.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * @param totalAmount số tiền phải trả, đã trừ {@code discountAmount}
 * @param heldAt      lúc giữ vé, quyết định giá (ADR-0023); null = đơn cũ, từ trước khi có giá động
 */
record Order(UUID id, long userId, long performanceId, Long salePhaseId, UUID holdId, Status status, long totalAmount,
        long discountAmount, String currency, String idempotencyKey, Instant heldAt, Instant expiresAt, List<Item> items) {

    /**
     * RESERVED → PAYMENT_PROCESSING → CONFIRMING → PAID → TICKET_ISSUED. CONFIRMING: tiền đã về, chờ inventory bán vé
     * (ADR-0016); monolith đi qua nó ngay trong một transaction. Nhánh phụ: PAYMENT_PROCESSING ⇄ PAYMENT_FAILED;
     * RESERVED | PAYMENT_FAILED → CANCELLED; mọi trạng thái chưa trả tiền → EXPIRED; PAID | TICKET_ISSUED → REFUNDED khi suất diễn bị
     * huỷ (ADR-0026). PENDING không dùng.
     */
    enum Status {
        PENDING, RESERVED, PAYMENT_PROCESSING, CONFIRMING, PAID, TICKET_ISSUED, EXPIRED, CANCELLED, PAYMENT_FAILED, REFUNDED
    }

    Order discounted(long discount) {
        return new Order(id, userId, performanceId, salePhaseId, holdId, status, totalAmount - discount, discount, currency, idempotencyKey,
                heldAt, expiresAt, items);
    }

    /** Đúng một trong {@code seatId} và {@code gaInventoryId} khác null. */
    record Item(Long seatId, Long gaInventoryId, long priceZoneId, long unitPrice, int quantity) {
    }
}
