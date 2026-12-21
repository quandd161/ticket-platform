package com.ticketing.inventory.internal;

import org.springframework.stereotype.Component;

/**
 * v2b — cùng câu conditional UPDATE với v2, chỉ khác thứ tự trong transaction (xem {@link HoldService}):
 * INSERT hold → INSERT hold_item → UPDATE ga_inventory → COMMIT. Lock dòng nóng chỉ còn bao trùm
 * UPDATE + COMMIT thay vì UPDATE + 2 INSERT + 3 round-trip + COMMIT.
 */
@Component
class LockLateGaReservation implements GaReservationStrategy {

    private final ConditionalUpdateGaReservation conditionalUpdate;

    LockLateGaReservation(ConditionalUpdateGaReservation conditionalUpdate) {
        this.conditionalUpdate = conditionalUpdate;
    }

    @Override
    public InventoryProperties.GaStrategy kind() {
        return InventoryProperties.GaStrategy.V2B_LOCK_LATE;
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
