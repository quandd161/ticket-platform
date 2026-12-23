package com.ticketing.inventory;

import java.util.UUID;

/**
 * Kết thúc hold đã checkout. Tách khỏi {@link InventoryApi} vì đây là các bước của saga (ADR-0016): khi inventory là service riêng thì
 * chúng đến qua Kafka chứ không qua lời gọi trực tiếp. Mọi thao tác idempotent.
 */
public interface HoldSettlement {

    /**
     * Bán vé của hold: ACTIVE → CONVERTED, quota giữ nguyên. Gọi lại vẫn trả true. Ném lỗi {@code 503} khi chưa kết luận được,
     * {@code 404} khi hold không tồn tại.
     *
     * @return false nếu vé đã được trả về kho
     */
    boolean confirmSale(UUID holdId);

    boolean isSold(UUID holdId);

    /** Trả vé của hold đã checkout về kho. Hold không còn ACTIVE: không làm gì. */
    void releaseHold(UUID holdId);
}
