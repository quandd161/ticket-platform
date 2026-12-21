package com.ticketing.inventory.internal;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.ticketing.shared.BusinessException;

/**
 * v1 — pessimistic lock. {@code SELECT ... FOR UPDATE} khoá dòng tới hết transaction, nên bước
 * kiểm tra và bước ghi không còn khe hở như v0. Giá phải trả: hai round-trip trong lúc giữ lock,
 * và request "hết vé" cũng phải xếp hàng chờ lock mới biết là hết.
 */
@Component
class SelectForUpdateGaReservation implements GaReservationStrategy {

    private final JdbcClient jdbc;

    SelectForUpdateGaReservation(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public InventoryProperties.GaStrategy kind() {
        return InventoryProperties.GaStrategy.V1_SELECT_FOR_UPDATE;
    }

    @Override
    public boolean reserve(long gaInventoryId, int quantity) {
        Integer available = jdbc.sql("SELECT available FROM ga_inventory WHERE id = ? FOR UPDATE")
                .param(gaInventoryId)
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> BusinessException.notFound("ga_inventory", gaInventoryId));
        if (available < quantity) {
            return false;
        }
        jdbc.sql("UPDATE ga_inventory SET available = available - ?, version = version + 1 WHERE id = ?")
                .params(quantity, gaInventoryId)
                .update();
        return true;
    }
}
