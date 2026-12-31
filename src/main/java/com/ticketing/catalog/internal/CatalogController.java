package com.ticketing.catalog.internal;

import java.time.Duration;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.catalog.internal.CatalogDtos.CreateEvent;
import com.ticketing.catalog.internal.CatalogDtos.CreatePerformance;
import com.ticketing.catalog.internal.CatalogDtos.CreateVenue;
import com.ticketing.catalog.internal.CatalogDtos.EventPage;
import com.ticketing.catalog.internal.CatalogDtos.EventView;
import com.ticketing.catalog.internal.CatalogDtos.GatePerformances;
import com.ticketing.catalog.internal.CatalogDtos.ListedStatus;
import com.ticketing.catalog.internal.CatalogDtos.PerformanceView;
import com.ticketing.catalog.internal.CatalogDtos.PriceList;
import com.ticketing.catalog.internal.CatalogDtos.Venues;
import com.ticketing.catalog.internal.CatalogDtos.VenueView;
import com.ticketing.identity.ForOrganizers;
import com.ticketing.identity.OrganizerLookup.Kind;
import com.ticketing.identity.OrganizerScope;

@RestController
class CatalogController {

    private final CatalogService catalog;

    CatalogController(CatalogService catalog) {
        this.catalog = catalog;
    }

    // ---------- quản lý ----------

    @ForOrganizers(shared = true)
    @PostMapping("/api/admin/venues")
    @ResponseStatus(HttpStatus.CREATED)
    VenueView createVenue(@RequestBody CreateVenue req) {
        return catalog.createVenue(req);
    }

    /** 200 địa điểm mới nhất, để chọn khi tạo suất diễn. */
    @ForOrganizers(shared = true)
    @GetMapping("/api/admin/venues")
    Venues venues() {
        return new Venues(catalog.venues());
    }

    @ForOrganizers
    @PostMapping("/api/admin/events")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Long> createEvent(OrganizerScope scope, @RequestBody CreateEvent req) {
        return Map.of("id", catalog.createEvent(req, scope.limited() ? scope.organizerId() : req.organizerId()));
    }

    /** Như {@code GET /api/events}, nhưng ban tổ chức chỉ thấy sự kiện của mình. */
    @ForOrganizers
    @GetMapping("/api/admin/events")
    EventPage managedEvents(OrganizerScope scope, @RequestParam(defaultValue = "PUBLISHED") ListedStatus status,
            @RequestParam(required = false) Long after, @RequestParam(defaultValue = "20") int limit) {
        return catalog.events(status, scope.organizerId(), after, limit);
    }

    /** Suất diễn mà máy quét này soát được: từ hôm qua (suất diễn qua nửa đêm) tới 30 ngày nữa. */
    @ForOrganizers
    @GetMapping("/api/gate/performances")
    GatePerformances atTheGate(OrganizerScope scope) {
        return new GatePerformances(catalog.atTheGate(scope.organizerId()));
    }

    /** @param organizerId trống = chỉ admin quản lý */
    record Assignment(Long organizerId) {
    }

    /** Giao sự kiện cho một ban tổ chức. Chỉ admin: đây là việc cho người khác quyền. */
    @PutMapping("/api/admin/events/{eventId}/organizer")
    EventView assign(@PathVariable long eventId, @RequestHeader("X-User-Id") long admin, @RequestBody Assignment req) {
        return catalog.assign(eventId, req.organizerId(), admin);
    }

    @ForOrganizers
    @PostMapping("/api/admin/performances")
    @ResponseStatus(HttpStatus.CREATED)
    PerformanceView createPerformance(OrganizerScope scope, @RequestBody CreatePerformance req) {
        scope.require(Kind.EVENT, req.eventId());
        return catalog.createPerformance(req);
    }

    // ---------- public ----------

    @GetMapping("/api/events")
    EventPage events(@RequestParam(defaultValue = "PUBLISHED") ListedStatus status,
            @RequestParam(required = false) Long after, @RequestParam(defaultValue = "20") int limit) {
        return catalog.events(status, null, after, limit);
    }

    @GetMapping("/api/events/{eventId}")
    EventView event(@PathVariable long eventId) {
        return catalog.event(eventId);
    }

    /** Giá đổi theo thời gian (ADR-0023). Người mua trả giá lúc giữ vé, xem {@link com.ticketing.catalog.CatalogApi#prices}. */
    @GetMapping("/api/performances/{performanceId}/prices")
    ResponseEntity<PriceList> prices(@PathVariable long performanceId) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofSeconds(1)).cachePublic()).body(catalog.priceList(performanceId));
    }

    @GetMapping("/api/performances/{performanceId}")
    PerformanceView performance(@PathVariable long performanceId) {
        return catalog.performance(performanceId);
    }
}
