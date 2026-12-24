package com.ticketing.order.internal;

import java.util.UUID;

import org.springframework.stereotype.Component;

import com.ticketing.inventory.HoldSettlement;
import com.ticketing.order.InventorySteps;

/** Monolith: inventory ở cùng tiến trình và cùng DB. */
@Component
class DirectInventorySteps implements InventorySteps {

    private final HoldSettlement holds;

    DirectInventorySteps(HoldSettlement holds) {
        this.holds = holds;
    }

    @Override
    public Answer confirmSale(UUID orderId, UUID holdId) {
        return holds.confirmSale(holdId) ? Answer.SOLD : Answer.GONE;
    }

    @Override
    public void releaseWithOrder(UUID holdId) {
        // v3 trả vé ở Redis, không rollback được: phải chờ đơn huỷ xong
    }

    @Override
    public void releaseAfterOrder(UUID holdId) {
        holds.releaseHold(holdId);
    }

    @Override
    public void returnTicket(UUID ticketId, UUID holdId, Long seatId) {
        holds.returnTicket(ticketId, holdId, seatId);
    }

    @Override
    public boolean soldWithoutOrder(UUID holdId) {
        return holds.isSold(holdId);
    }
}
