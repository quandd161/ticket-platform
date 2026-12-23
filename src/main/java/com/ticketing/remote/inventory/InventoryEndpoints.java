package com.ticketing.remote.inventory;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.inventory.GaAvailability;
import com.ticketing.inventory.HeldTickets;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.inventory.StockAudit;
import com.ticketing.remote.InternalStock;

/** {@link InventoryApi} qua HTTP, cho core. */
@RestController
class InventoryEndpoints {

    private final InventoryApi inventory;

    InventoryEndpoints(InventoryApi inventory) {
        this.inventory = inventory;
    }

    @PostMapping("/internal/stock/ga")
    long initializeGa(@RequestBody InternalStock.Ga r) {
        return inventory.initializeGa(r.performanceId(), r.sectionId(), r.priceZoneId(), r.total());
    }

    @PostMapping("/internal/stock/seats")
    void initializeSeats(@RequestBody InternalStock.Seats r) {
        inventory.initializeSeats(r.performanceId(), r.sectionId(), r.priceZoneId(), r.seats());
    }

    @GetMapping("/internal/performances/{performanceId}/seated-sections")
    Map<Long, Long> seatedSections(@PathVariable long performanceId) {
        return inventory.seatedSections(performanceId);
    }

    @GetMapping("/internal/performances/{performanceId}/ga")
    List<GaAvailability> ga(@PathVariable long performanceId) {
        return inventory.gaAvailability(performanceId);
    }

    @GetMapping("/internal/performances/{performanceId}/tickets-left")
    boolean hasTicketsLeft(@PathVariable long performanceId) {
        return inventory.hasTicketsLeft(performanceId);
    }

    @PostMapping("/internal/holds/{holdId}/checkout")
    HeldTickets beginCheckout(@PathVariable UUID holdId, @RequestBody InternalStock.Checkout r) {
        return inventory.beginCheckout(holdId, r.userId(), r.proposedOrderId());
    }

    @GetMapping("/internal/performances/{performanceId}/audit")
    StockAudit audit(@PathVariable long performanceId) {
        return inventory.audit(performanceId);
    }

    @GetMapping("/internal/performances/{performanceId}/sold-holds")
    List<UUID> soldHolds(@PathVariable long performanceId) {
        return inventory.soldHolds(performanceId);
    }
}
