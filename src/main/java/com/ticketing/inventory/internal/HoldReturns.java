package com.ticketing.inventory.internal;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Trả lại những gì hold đã chiếm trong DB, sau khi hold rời ACTIVE và trong cùng transaction đó.
 * Quota trước, kho sau: cùng thứ tự khoá với lúc tạo hold, nên hai chiều không deadlock nhau.
 */
@Component
class HoldReturns {

    private static final Logger log = LoggerFactory.getLogger(HoldReturns.class);

    private final InventoryRepository repo;
    private final QuotaCounter quotaCounter;

    HoldReturns(InventoryRepository repo, QuotaCounter quotaCounter) {
        this.repo = repo;
        this.quotaCounter = quotaCounter;
    }

    /**
     * Trả một vé đã bán. Gọi trong transaction. Sổ sách không khớp thì ghi log rồi bỏ qua chứ không ném lỗi: thử lại cũng vậy, mà lệnh này nằm cùng
     * hàng với các lệnh bán vé (ADR-0016) nên sẽ chặn chúng.
     *
     * @param commit trả kho và COMMIT luôn; xem {@link InventoryRepository#THEN_COMMIT}
     * @return quota vừa trả; rỗng nếu vé này đã về kho từ trước, hoặc hold không chiếm quota
     */
    Optional<Quota> giveBackSold(UUID ticketId, UUID holdId, Long seatId, boolean commit) {
        if (!repo.recordReturned(ticketId, holdId)) {
            return Optional.empty();
        }
        Hold hold = repo.findHold(holdId).orElse(null);
        Hold.Item item = repo.takeFromSold(holdId, seatId).orElse(null);
        if (hold == null || item == null) {
            log.error("Ticket {} was returned but hold {} has no such sold ticket (seat {})", ticketId, holdId, seatId);
            return Optional.empty();
        }
        var quota = Optional.ofNullable(hold.salePhaseId()).map(phase -> Quota.toGiveBack(hold.userId(), phase, 1));
        quota.ifPresent(q -> quotaCounter.giveBack(List.of(q)));
        if (!repo.putBack(item, hold.performanceId(), commit)) {
            log.error("Ticket {} of hold {} has no place in the stock: {}", ticketId, holdId, item);
        }
        return quota;
    }

    void giveBack(List<UUID> holdIds) {
        giveBack(holdIds, false);
    }

    /** @param commit trả kho và COMMIT luôn; xem {@link InventoryRepository#THEN_COMMIT} */
    void giveBack(List<UUID> holdIds, boolean commit) {
        quotaCounter.giveBack(repo.quotasOf(holdIds));
        repo.returnStock(holdIds, commit);
    }
}
