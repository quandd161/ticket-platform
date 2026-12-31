package com.ticketing.catalog.internal;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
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

    record Venues(List<VenueView> venues) {
    }

    /** @param organizer tên người mua đọc. Có {@code organizerId} thì luôn là tên của ban đó, để không ban nào mượn tên ban khác */
    record CreateEvent(String name, String description, String organizer, Long organizerId) {
    }

    /** @param organizerId ban tổ chức quản lý; null = chưa giao cho ai */
    record EventView(long id, String name, String description, String organizer, String status,
            List<PerformanceSummary> performances, @JsonInclude(JsonInclude.Include.NON_NULL) Long organizerId) {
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

    /** Một dòng để người soát vé chọn đúng suất mình đang đứng cổng. */
    record GatePerformance(long id, String event, String venue, Instant startsAt, String status) {
    }

    record GatePerformances(List<GatePerformance> performances) {
    }

    record PerformanceSummary(long id, long venueId, Instant startsAt, String status) {
    }

    record PriceZoneSpec(String code, String name, long price, List<String> sectionCodes) {
    }

    record CreatePerformance(long eventId, long venueId, Instant startsAt, List<PriceZoneSpec> priceZones) {
    }

    record Seat(long id, int number, int x) {
    }

    record SeatRow(String label, int y, List<Seat> seats) {
    }

    record SeatedSection(long id, String code, String name, long priceZoneId, List<SeatRow> rows) {
    }

    /** Phần tĩnh của sơ đồ ghế. Trạng thái ghế lấy ở {@code /availability}, giá ở {@code /prices}. */
    record SeatMap(long performanceId, List<ZoneName> priceZones, List<SeatedSection> sections) {
    }

    /** @param price giá lúc này; {@code basePrice} giá gốc */
    record PriceZoneView(long id, String code, String name, long price, long basePrice, String currency) {
    }

    record ZoneName(long id, String code, String name) {
    }

    record PriceList(long performanceId, List<PriceZoneView> priceZones, Instant serverTime) {
    }

    record PerformanceView(long id, long eventId, long venueId, Instant startsAt, String status,
            List<PriceZoneView> priceZones, List<GaAvailability> gaInventories, List<SalePhase> salePhases, Instant serverTime) {
    }
}
