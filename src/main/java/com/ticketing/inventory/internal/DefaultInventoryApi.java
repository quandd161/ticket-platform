package com.ticketing.inventory.internal;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.ticketing.inventory.GaAvailability;
import com.ticketing.inventory.HeldTickets;
import com.ticketing.inventory.HoldSettlement;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.inventory.SeatPosition;
import com.ticketing.inventory.StockAudit;

@Service
class DefaultInventoryApi implements InventoryApi, HoldSettlement {

    private final InventoryRepository repo;
    private final SeatRepository seatRepo;
    private final InventoryProperties props;
    private final Holds holds;
    private final StockAuditor auditor;

    DefaultInventoryApi(InventoryRepository repo, SeatRepository seatRepo, InventoryProperties props, Holds holds,
            StockAuditor auditor) {
        this.repo = repo;
        this.seatRepo = seatRepo;
        this.props = props;
        this.holds = holds;
        this.auditor = auditor;
    }

    @Override
    public long initializeGa(long performanceId, long sectionId, long priceZoneId, int total) {
        return repo.insertGa(performanceId, sectionId, priceZoneId, total, props.bucketsForNewGa());
    }

    @Override
    public void initializeSeats(long performanceId, long sectionId, long priceZoneId, List<SeatPosition> seats) {
        if (!seats.isEmpty()) {
            seatRepo.insert(performanceId, sectionId, priceZoneId, seats);
        }
    }

    @Override
    public Map<Long, Long> seatedSections(long performanceId) {
        return seatRepo.sections(performanceId);
    }

    @Override
    public List<GaAvailability> gaAvailability(long performanceId) {
        return repo.gaAvailability(performanceId);
    }

    @Override
    public boolean hasTicketsLeft(long performanceId) {
        return repo.gaAvailability(performanceId).stream().anyMatch(ga -> ga.available() > 0) || seatRepo.anyAvailable(performanceId);
    }

    @Override
    public HeldTickets beginCheckout(UUID holdId, long userId, UUID proposedOrderId) {
        var checkout = holds.beginCheckout(holdId, userId, proposedOrderId);
        Hold h = checkout.hold();
        Map<Long, Long> zoneOfSeat = h.seated() ? seatRepo.priceZones(h.performanceId(), h.seatIds()) : Map.of();
        var items = h.items().stream().map(i -> new HeldTickets.Item(i.seatId(), i.gaInventoryId(),
                i.seatId() != null ? zoneOfSeat.get(i.seatId()) : repo.priceZoneOfGa(i.gaInventoryId()),
                i.quantity())).toList();
        return new HeldTickets(h.id(), checkout.orderId(), h.performanceId(), h.salePhaseId(), h.createdAt(), h.expiresAt(), items);
    }

    @Override
    public StockAudit audit(long performanceId) {
        return auditor.audit(performanceId);
    }

    @Override
    public List<UUID> soldHolds(long performanceId) {
        return auditor.soldHolds(performanceId);
    }

    @Override
    public boolean confirmSale(UUID holdId) {
        return holds.convert(holdId);
    }

    @Override
    public boolean isSold(UUID holdId) {
        return holds.isSold(holdId);
    }

    @Override
    public void returnTicket(UUID ticketId, UUID holdId, Long seatId) {
        holds.returnTicket(ticketId, holdId, seatId);
    }

    @Override
    public void releaseHold(UUID holdId) {
        holds.releaseCheckedOut(holdId);
    }
}
