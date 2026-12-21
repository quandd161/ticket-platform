package com.ticketing.inventory.internal;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * v2b+precheck — giữ ưu điểm của v2b khi còn vé, sửa nhược điểm khi hết vé: trước khi mở transaction,
 * đọc {@code available} (snapshot, không lock). Nếu đã không đủ thì từ chối ngay, không INSERT, không rollback.
 * Đọc có thể cũ: tệ nhất là báo hết vé hơi sớm khi kho đang về 0 / vừa được trả — không bao giờ oversell,
 * vì quyết định cuối vẫn là conditional UPDATE.
 */
@Component
class LockLatePrecheckGaReservation implements GaReservationStrategy {

    private final ConditionalUpdateGaReservation conditionalUpdate;
    private final JdbcClient jdbc;

    LockLatePrecheckGaReservation(ConditionalUpdateGaReservation conditionalUpdate, JdbcClient jdbc) {
        this.conditionalUpdate = conditionalUpdate;
        this.jdbc = jdbc;
    }

    @Override
    public InventoryProperties.GaStrategy kind() {
        return InventoryProperties.GaStrategy.V2B_LOCK_LATE_PRECHECK;
    }

    @Override
    public boolean definitelySoldOut(long gaInventoryId, int quantity) {
        return jdbc.sql("SELECT available FROM ga_inventory WHERE id = ?")
                .param(gaInventoryId)
                .query(Integer.class)
                .optional()
                .map(available -> available < quantity)
                .orElse(false); // id sai: để reserve() báo not-found như các chiến lược khác
    }

    @Override
    public boolean reserve(long gaInventoryId, int quantity) {
        return conditionalUpdate.reserve(gaInventoryId, quantity);
    }

    @Override
    public boolean lockLate() {
        return true;
    }
}
