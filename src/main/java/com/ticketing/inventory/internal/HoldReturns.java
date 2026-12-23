package com.ticketing.inventory.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Component;


/**
 * Trả lại những gì hold đã chiếm trong DB, sau khi hold rời ACTIVE và trong cùng transaction đó.
 * Quota trước, kho sau: cùng thứ tự khoá với lúc tạo hold, nên hai chiều không deadlock nhau.
 */
@Component
class HoldReturns {

    private final InventoryRepository repo;
    private final QuotaCounter quotaCounter;

    HoldReturns(InventoryRepository repo, QuotaCounter quotaCounter) {
        this.repo = repo;
        this.quotaCounter = quotaCounter;
    }

    void giveBack(List<UUID> holdIds) {
        quotaCounter.giveBack(repo.quotasOf(holdIds));
        repo.returnStock(holdIds);
    }
}
