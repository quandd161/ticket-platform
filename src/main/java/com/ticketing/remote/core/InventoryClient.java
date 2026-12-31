package com.ticketing.remote.core;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;

import com.ticketing.inventory.GaAvailability;
import com.ticketing.inventory.HeldTickets;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.inventory.SeatPosition;
import com.ticketing.inventory.StockAudit;
import com.ticketing.remote.InternalStock;
import com.ticketing.remote.RemoteProperties;
import com.ticketing.remote.ServiceClient;

import io.micrometer.observation.ObservationRegistry;

import tools.jackson.databind.json.JsonMapper;

@Component
class InventoryClient implements InventoryApi {

    private final ServiceClient inventory;

    InventoryClient(RemoteProperties props, JsonMapper json, ObservationRegistry observations) {
        this.inventory = new ServiceClient("inventory", props.inventoryUrl(), props, json, observations);
    }

    /** Core rollback sau khi kho đã tạo: kho đó thuộc một id suất diễn không ai dùng, vô hại. */
    @Override
    public long initializeGa(long performanceId, long sectionId, long priceZoneId, int total) {
        return inventory.post(Long.class, "/internal/stock/ga", new InternalStock.Ga(performanceId, sectionId, priceZoneId, total));
    }

    @Override
    public void initializeSeats(long performanceId, long sectionId, long priceZoneId, List<SeatPosition> seats) {
        inventory.post(Void.class, "/internal/stock/seats", new InternalStock.Seats(performanceId, sectionId, priceZoneId, seats));
    }

    @Override
    public Map<Long, Long> seatedSections(long performanceId) {
        return inventory.get(new ParameterizedTypeReference<>() { }, "/internal/performances/{id}/seated-sections", performanceId);
    }

    @Override
    public List<GaAvailability> gaAvailability(long performanceId) {
        return inventory.get(new ParameterizedTypeReference<>() { }, "/internal/performances/{id}/ga", performanceId);
    }

    @Override
    public boolean hasTicketsLeft(long performanceId) {
        return inventory.get(Boolean.class, "/internal/performances/{id}/tickets-left", performanceId);
    }

    @Override
    public HeldTickets beginCheckout(UUID holdId, long userId, UUID proposedOrderId) {
        return inventory.post(HeldTickets.class, "/internal/holds/{id}/checkout", new InternalStock.Checkout(userId, proposedOrderId), holdId);
    }

    @Override
    public StockAudit audit(long performanceId) {
        return inventory.get(StockAudit.class, "/internal/performances/{id}/audit", performanceId);
    }

    @Override
    public List<UUID> soldHolds(long performanceId) {
        return inventory.get(new ParameterizedTypeReference<>() { }, "/internal/performances/{id}/sold-holds", performanceId);
    }
}
