package com.ticketing.inventory.internal;

import java.util.UUID;

/** Vòng đời hold. Hai cách làm: {@link HoldService} (v0–v2c, Postgres) và {@link RedisHoldService} (v3). */
interface Holds {

    record HoldResult(Hold hold, boolean replayed) {
    }

    HoldResult holdGa(long userId, long performanceId, String idempotencyKey, long gaInventoryId, int quantity);

    Hold get(UUID holdId, long userId);

    /** Huỷ hold, trả kho. Idempotent: hold không còn ACTIVE → không làm gì. */
    void release(UUID holdId, long userId);

    /** Một lô của sweeper. @return số hold vừa chuyển sang hết hạn. */
    int expireOverdue();
}
