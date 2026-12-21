package com.ticketing.inventory.internal;

/**
 * Cách trừ kho vé đứng. Mỗi phiên bản P2 (v0 → v3) là một implementation, chọn bằng
 * {@code ticketing.inventory.ga-strategy}. Được gọi bên trong transaction tạo hold.
 */
interface GaReservationStrategy {

    InventoryProperties.GaStrategy kind();

    /** @return true nếu trừ được {@code quantity} vé; false nếu không đủ. */
    boolean reserve(long gaInventoryId, int quantity);

    /**
     * true: ghi hold/hold_item TRƯỚC rồi mới trừ kho, để lock trên dòng kho chỉ giữ từ lúc trừ tới COMMIT.
     * Đổi lại, request hết vé đã INSERT xong mới biết và phải rollback.
     */
    default boolean lockLate() {
        return false;
    }

    /**
     * Kiểm tra nhanh trước khi mở transaction. true = chắc chắn hết vé, từ chối luôn.
     * Được phép đọc số cũ (không lock): quyết định cuối cùng vẫn là {@link #reserve}.
     */
    default boolean definitelySoldOut(long gaInventoryId, int quantity) {
        return false;
    }
}
