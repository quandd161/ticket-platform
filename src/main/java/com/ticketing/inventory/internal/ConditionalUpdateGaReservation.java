package com.ticketing.inventory.internal;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.ticketing.shared.BusinessException;

/**
 * v2 — conditional UPDATE. Kiểm tra và trừ trong một câu lệnh. Khi dòng đang bị khoá, Postgres
 * chờ rồi đánh giá lại WHERE trên phiên bản mới nhất (EvalPlanQual), nên không thể oversell.
 * Hết vé thì WHERE sai, không lấy lock → request bị từ chối không phải xếp hàng.
 */
@Component
class ConditionalUpdateGaReservation implements GaReservationStrategy {

    private final JdbcClient jdbc;

    ConditionalUpdateGaReservation(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public InventoryProperties.GaStrategy kind() {
        return InventoryProperties.GaStrategy.V2_CONDITIONAL_UPDATE;
    }

    @Override
    public boolean reserve(long gaInventoryId, int quantity) {
        int updated = jdbc.sql("""
                UPDATE ga_inventory SET available = available - ?, version = version + 1
                WHERE id = ? AND available >= ?""")
                .params(quantity, gaInventoryId, quantity)
                .update();
        if (updated == 1) {
            return true;
        }
        // 0 dòng: hết vé hoặc id sai. Chỉ tra thêm ở nhánh hiếm này.
        boolean exists = jdbc.sql("SELECT count(*) FROM ga_inventory WHERE id = ?")
                .param(gaInventoryId).query(Long.class).single() > 0;
        if (!exists) {
            throw BusinessException.notFound("ga_inventory", gaInventoryId);
        }
        return false;
    }
}
