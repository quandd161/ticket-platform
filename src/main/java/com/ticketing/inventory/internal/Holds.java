package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;

import com.ticketing.shared.BusinessException;

/** Vòng đời hold. Hai cách làm: {@link HoldService} (v0–v2c, Postgres) và {@link RedisHoldService} (v3). */
interface Holds {

    record HoldResult(Hold hold, boolean replayed) {
    }

    record Checkout(Hold hold, UUID orderId) {
    }

    HoldResult holdGa(long userId, long performanceId, String idempotencyKey, long gaInventoryId, int quantity);

    Optional<Hold> find(UUID holdId);

    default Hold get(UUID holdId, long userId) {
        return find(holdId).filter(h -> h.userId() == userId)
                .orElseThrow(() -> BusinessException.notFound("hold", holdId));
    }

    /** User huỷ hold, trả kho. Idempotent: hold không còn ACTIVE → không làm gì. Đã checkout → 409. */
    void release(UUID holdId, long userId);

    /** Như {@link #release} nhưng do module order gọi, sau khi đơn đã huỷ. */
    void releaseCheckedOut(UUID holdId);

    /** @see com.ticketing.inventory.InventoryApi#beginCheckout */
    Checkout beginCheckout(UUID holdId, long userId, UUID proposedOrderId);

    /** @see com.ticketing.inventory.HoldSettlement#confirmSale */
    boolean convert(UUID holdId);

    /** @see com.ticketing.inventory.HoldSettlement#returnTicket */
    void returnTicket(UUID ticketId, UUID holdId, Long seatId);

    /** @see com.ticketing.inventory.HoldSettlement#isSold */
    default boolean isSold(UUID holdId) {
        return find(holdId).filter(h -> h.status() == Hold.Status.CONVERTED).isPresent();
    }

    /**
     * Một lô của sweeper.
     *
     * @param now  hold hết hạn trước lúc này là quá hạn; phải là thời điểm đã dùng để hỏi {@code keep}
     * @param keep hold quá hạn nhưng chưa được thu hồi
     * @return số hold vừa chuyển sang hết hạn
     */
    int expireOverdue(Instant now, Collection<UUID> keep);

    static BusinessException inCheckout() {
        return new BusinessException(HttpStatus.CONFLICT, "hold-in-checkout", "Cancel the order instead of the hold");
    }

    static BusinessException expired() {
        return new BusinessException(HttpStatus.GONE, "hold-expired", "The hold is no longer active");
    }
}
