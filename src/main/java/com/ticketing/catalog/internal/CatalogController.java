package com.ticketing.catalog.internal;

import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.catalog.internal.CatalogDtos.CreateEvent;
import com.ticketing.catalog.internal.CatalogDtos.CreatePerformance;
import com.ticketing.catalog.internal.CatalogDtos.CreateVenue;
import com.ticketing.catalog.internal.CatalogDtos.EventPage;
import com.ticketing.catalog.internal.CatalogDtos.EventView;
import com.ticketing.catalog.internal.CatalogDtos.ListedStatus;
import com.ticketing.catalog.internal.CatalogDtos.PerformanceView;
import com.ticketing.catalog.internal.CatalogDtos.VenueView;
import com.ticketing.inventory.GaAvailability;
import com.ticketing.inventory.InventoryApi;

@RestController
class CatalogController {

    private final CatalogService catalog;
    private final InventoryApi inventory;

    CatalogController(CatalogService catalog, InventoryApi inventory) {
        this.catalog = catalog;
        this.inventory = inventory;
    }

    // ---------- admin (P1 chưa có auth) ----------

    @PostMapping("/api/admin/venues")
    @ResponseStatus(HttpStatus.CREATED)
    VenueView createVenue(@RequestBody CreateVenue req) {
        return catalog.createVenue(req);
    }

    @PostMapping("/api/admin/events")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> createEvent(@RequestBody CreateEvent req) {
        return Map.of("id", catalog.createEvent(req));
    }

    @PostMapping("/api/admin/performances")
    @ResponseStatus(HttpStatus.CREATED)
    PerformanceView createPerformance(@RequestBody CreatePerformance req) {
        return catalog.createPerformance(req);
    }

    // ---------- public ----------

    @GetMapping("/api/events")
    EventPage events(@RequestParam(defaultValue = "PUBLISHED") ListedStatus status,
            @RequestParam(required = false) Long after, @RequestParam(defaultValue = "20") int limit) {
        return catalog.events(status, after, limit);
    }

    @GetMapping("/api/events/{eventId}")
    EventView event(@PathVariable long eventId) {
        return catalog.event(eventId);
    }

    @GetMapping("/api/performances/{performanceId}")
    PerformanceView performance(@PathVariable long performanceId) {
        return catalog.performance(performanceId);
    }

    @GetMapping("/api/performances/{performanceId}/availability")
    List<GaAvailability> availability(@PathVariable long performanceId) {
        return inventory.gaAvailability(performanceId);
    }
}
