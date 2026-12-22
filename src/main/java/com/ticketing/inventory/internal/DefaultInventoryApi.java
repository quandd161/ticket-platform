package com.ticketing.inventory.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.ticketing.inventory.GaAvailability;
import com.ticketing.inventory.HeldTickets;
import com.ticketing.inventory.InventoryApi;

@Service
class DefaultInventoryApi implements InventoryApi {

    private final InventoryRepository repo;
    private final InventoryProperties props;
    private final Holds holds;

    DefaultInventoryApi(InventoryRepository repo, InventoryProperties props, Holds holds) {
        this.repo = repo;
        this.props = props;
        this.holds = holds;
    }

    @Override
    public long initializeGa(long performanceId, long sectionId, long priceZoneId, int total) {
        return repo.insertGa(performanceId, sectionId, priceZoneId, total, props.bucketsForNewGa());
    }

    @Override
    public void initializeSeats(long performanceId, long priceZoneId, long[] seatIds) {
        if (seatIds.length > 0) {
            repo.insertSeats(performanceId, priceZoneId, seatIds);
        }
    }

    @Override
    public List<GaAvailability> gaAvailability(long performanceId) {
        return repo.gaAvailability(performanceId);
    }

    @Override
    public HeldTickets beginCheckout(UUID holdId, long userId, UUID proposedOrderId) {
        var checkout = holds.beginCheckout(holdId, userId, proposedOrderId);
        Hold h = checkout.hold();
        var items = h.items().stream().map(i -> new HeldTickets.Item(i.gaInventoryId(),
                repo.priceZoneOfGa(i.gaInventoryId()), i.quantity())).toList();
        return new HeldTickets(h.id(), checkout.orderId(), h.performanceId(), h.salePhaseId(), h.expiresAt(), items);
    }

    @Override
    public boolean confirmSale(UUID holdId) {
        return holds.convert(holdId);
    }

    @Override
    public boolean isSold(UUID holdId) {
        return holds.find(holdId).filter(h -> h.status() == Hold.Status.CONVERTED).isPresent();
    }

    @Override
    public void releaseHold(UUID holdId) {
        holds.releaseCheckedOut(holdId);
    }
}
