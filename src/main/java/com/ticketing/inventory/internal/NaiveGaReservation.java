package com.ticketing.inventory.internal;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.ticketing.shared.BusinessException;

/**
 * v0 — ngây thơ, CỐ Ý SAI. Đọc {@code available}, kiểm tra trong Java, rồi ghi giá trị tuyệt đối.
 * <p>
 * Ở READ COMMITTED, hai transaction cùng đọc available=1 → cả hai thấy đủ → cả hai ghi 0
 * → bán 2 vé trong khi chỉ còn 1 (lost update). Dùng để tái hiện oversell bằng k6.
 */
@Component
class NaiveGaReservation implements GaReservationStrategy {

    private final JdbcClient jdbc;

    NaiveGaReservation(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public InventoryProperties.GaStrategy kind() {
        return InventoryProperties.GaStrategy.V0_NAIVE;
    }

    @Override
    public boolean reserve(long gaInventoryId, int quantity) {
        Integer available = jdbc.sql("SELECT available FROM ga_inventory WHERE id = ?")
                .param(gaInventoryId)
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> BusinessException.notFound("ga_inventory", gaInventoryId));
        if (available < quantity) {
            return false;
        }
        jdbc.sql("UPDATE ga_inventory SET available = ?, version = version + 1 WHERE id = ?")
                .param(available - quantity)
                .param(gaInventoryId)
                .update();
        return true;
    }
}
