package com.ticketing.inventory.internal;

/**
 * Cách trừ kho vé đứng. Mỗi phiên bản P2 (v0 → v3) là một implementation, chọn bằng
 * {@code ticketing.inventory.ga-strategy}. Được gọi bên trong transaction tạo hold.
 */
interface GaReservationStrategy {

    InventoryProperties.GaStrategy kind();

    /** @return true nếu trừ được {@code quantity} vé; false nếu không đủ. */
    boolean reserve(long gaInventoryId, int quantity);
}
