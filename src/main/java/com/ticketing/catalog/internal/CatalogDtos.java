package com.ticketing.catalog.internal;

import java.time.Instant;
import java.util.List;

import com.ticketing.campaign.SalePhase;
import com.ticketing.inventory.GaAvailability;

final class CatalogDtos {

    private CatalogDtos() {
    }

    enum SectionKind {
        SEATED, GA
    }

    /** GA: dùng capacity. SEATED: sinh rows × seatsPerRow ghế. */
    record SectionSpec(String code, String name, SectionKind kind, Integer capacity, Integer rows,
            Integer seatsPerRow) {
    }

    record CreateVenue(String name, String city, List<SectionSpec> sections) {
    }

    record SectionView(long id, String code, String name, SectionKind kind, int capacity) {
    }

    record VenueView(long id, String name, String city, List<SectionView> sections) {
    }

    record CreateEvent(String name, String description, String organizer) {
    }

    record EventView(long id, String name, String description, String organizer, String status,
            List<PerformanceSummary> performances) {
    }

    /** Trạng thái được phép liệt kê công khai (không có DRAFT). */
    enum ListedStatus {
        PUBLISHED, CANCELLED
    }

    /** @param nextPerformanceAt suất diễn sắp tới gần nhất; null nếu không còn suất nào */
    record EventSummary(long id, String name, String organizer, String status, Instant nextPerformanceAt) {
    }

    /** @param nextCursor truyền vào {@code after} để lấy trang sau; null = hết */
    record EventPage(List<EventSummary> items, Long nextCursor) {
    }

    record PerformanceSummary(long id, long venueId, Instant startsAt, String status) {
    }

    record PriceZoneSpec(String code, String name, long price, List<String> sectionCodes) {
    }

    record CreatePerformance(long eventId, long venueId, Instant startsAt, List<PriceZoneSpec> priceZones) {
    }

    record PriceZoneView(long id, String code, String name, long price, String currency) {
    }

    record PerformanceView(long id, long eventId, long venueId, Instant startsAt, String status,
            List<PriceZoneView> priceZones, List<GaAvailability> gaInventories, List<SalePhase> salePhases, Instant serverTime) {
    }
}
