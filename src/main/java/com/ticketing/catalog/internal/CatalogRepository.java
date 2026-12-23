package com.ticketing.catalog.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.catalog.Price;
import com.ticketing.catalog.internal.CatalogDtos.EventSummary;
import com.ticketing.catalog.internal.CatalogDtos.EventView;
import com.ticketing.catalog.internal.CatalogDtos.ListedStatus;
import com.ticketing.catalog.internal.CatalogDtos.PerformanceSummary;
import com.ticketing.catalog.internal.CatalogDtos.PriceZoneView;
import com.ticketing.catalog.internal.CatalogDtos.SectionKind;
import com.ticketing.catalog.internal.CatalogDtos.SectionView;
import com.ticketing.inventory.SeatPosition;

@Repository
class CatalogRepository {

    private final JdbcClient jdbc;

    CatalogRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    long insertVenue(String name, String city) {
        return jdbc.sql("INSERT INTO venue (name, city) VALUES (?, ?) RETURNING id")
                .params(name, city).query(Long.class).single();
    }

    long insertSection(long venueId, String code, String name, SectionKind kind, int capacity) {
        return jdbc.sql("INSERT INTO section (venue_id, code, name, kind, capacity) VALUES (?, ?, ?, ?, ?) RETURNING id")
                .params(venueId, code, name, kind.name(), capacity).query(Long.class).single();
    }

    /** Sinh ghế bằng một câu SQL (50k ghế không cần 50k round-trip). Hàng A, B, ... AA. */
    void generateSeats(long sectionId, int rows, int seatsPerRow) {
        jdbc.sql("""
                INSERT INTO seat (section_id, row_label, seat_number, x, y)
                SELECT ?, CASE WHEN r <= 26 THEN chr(64 + r) ELSE chr(64 + (r - 1) / 26) || chr(65 + (r - 1) % 26) END,
                       n, n * 10, r * 10
                FROM generate_series(1, ?) r, generate_series(1, ?) n""")
                .params(sectionId, rows, seatsPerRow).update();
    }

    List<SectionView> sections(long venueId) {
        return jdbc.sql("SELECT id, code, name, kind, capacity FROM section WHERE venue_id = ? ORDER BY id")
                .param(venueId)
                .query((rs, i) -> new SectionView(rs.getLong(1), rs.getString(2), rs.getString(3),
                        SectionKind.valueOf(rs.getString(4)), rs.getInt(5)))
                .list();
    }

    List<SeatPosition> seatPositions(long sectionId) {
        return jdbc.sql("""
                SELECT id, dense_rank() OVER (ORDER BY y), seat_number FROM seat
                WHERE section_id = ? ORDER BY y, seat_number""")
                .param(sectionId)
                .query((rs, i) -> new SeatPosition(rs.getLong(1), rs.getInt(2), rs.getInt(3))).list();
    }

    record PlacedSeat(long sectionId, String sectionCode, String sectionName, long seatId, String rowLabel, int number, int x, int y) {
    }

    List<PlacedSeat> seats(Collection<Long> sectionIds) {
        return jdbc.sql("""
                SELECT s.id, s.code, s.name, t.id, t.row_label, t.seat_number, t.x, t.y
                FROM section s JOIN seat t ON t.section_id = s.id
                WHERE s.id = ANY(?) ORDER BY s.id, t.y, t.seat_number""")
                .param(new SqlArrayValue("bigint", sectionIds.toArray()))
                .query((rs, i) -> new PlacedSeat(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5),
                        rs.getInt(6), rs.getInt(7), rs.getInt(8))).list();
    }

    boolean venueExists(long id) {
        return jdbc.sql("SELECT count(*) FROM venue WHERE id = ?").param(id).query(Long.class).single() > 0;
    }

    long insertEvent(String name, String description, String organizer) {
        return jdbc.sql("INSERT INTO event (name, description, organizer, status) VALUES (?, ?, ?, 'PUBLISHED') RETURNING id")
                .params(name, description, organizer).query(Long.class).single();
    }

    List<EventSummary> events(ListedStatus status, long beforeId, Instant now, int limit) {
        return jdbc.sql("""
                SELECT e.id, e.name, e.organizer, e.status,
                       (SELECT min(p.starts_at) FROM performance p
                        WHERE p.event_id = e.id AND p.starts_at > ? AND p.status <> 'CANCELLED')
                FROM event e WHERE e.status = ? AND e.id < ? ORDER BY e.id DESC LIMIT ?""")
                .params(Timestamp.from(now), status.name(), beforeId, limit)
                .query((rs, i) -> {
                    Timestamp next = rs.getTimestamp(5);
                    return new EventSummary(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            next == null ? null : next.toInstant());
                })
                .list();
    }

    Optional<EventView> event(long id) {
        return jdbc.sql("SELECT id, name, description, organizer, status FROM event WHERE id = ?")
                .param(id)
                .query((rs, i) -> new EventView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), List.of()))
                .optional()
                .map(e -> new EventView(e.id(), e.name(), e.description(), e.organizer(), e.status(),
                        performancesOf(e.id())));
    }

    private List<PerformanceSummary> performancesOf(long eventId) {
        return jdbc.sql("SELECT id, venue_id, starts_at, status FROM performance WHERE event_id = ? ORDER BY starts_at")
                .param(eventId)
                .query((rs, i) -> new PerformanceSummary(rs.getLong(1), rs.getLong(2),
                        rs.getTimestamp(3).toInstant(), rs.getString(4)))
                .list();
    }

    long insertPerformance(long eventId, long venueId, Instant startsAt) {
        return jdbc.sql("INSERT INTO performance (event_id, venue_id, starts_at, status) VALUES (?, ?, ?, 'ON_SALE') RETURNING id")
                .params(eventId, venueId, Timestamp.from(startsAt)).query(Long.class).single();
    }

    long insertPriceZone(long performanceId, String code, String name, long price) {
        return jdbc.sql("INSERT INTO price_zone (performance_id, code, name, price) VALUES (?, ?, ?, ?) RETURNING id")
                .params(performanceId, code, name, price).query(Long.class).single();
    }

    Optional<PerformanceSummary> performance(long id) {
        return jdbc.sql("SELECT id, venue_id, starts_at, status FROM performance WHERE id = ?")
                .param(id)
                .query((rs, i) -> new PerformanceSummary(rs.getLong(1), rs.getLong(2),
                        rs.getTimestamp(3).toInstant(), rs.getString(4)))
                .optional();
    }

    Optional<PerformanceInfo> performanceInfo(long id) {
        return jdbc.sql("""
                SELECT p.id, e.name, v.name, p.starts_at FROM performance p JOIN event e ON e.id = p.event_id JOIN venue v ON v.id = p.venue_id
                WHERE p.id = ?""").param(id)
                .query((rs, i) -> new PerformanceInfo(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()))
                .optional();
    }

    long eventOfPerformance(long performanceId) {
        return jdbc.sql("SELECT event_id FROM performance WHERE id = ?").param(performanceId).query(Long.class).single();
    }

    Map<Long, Price> prices(Collection<Long> priceZoneIds) {
        return jdbc.sql("SELECT id, price, currency FROM price_zone WHERE id = ANY(?)")
                .param(new SqlArrayValue("bigint", priceZoneIds.toArray()))
                .query((rs, i) -> Map.entry(rs.getLong(1), new Price(rs.getLong(2), rs.getString(3)))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    List<PriceZoneView> priceZones(long performanceId) {
        return jdbc.sql("SELECT id, code, name, price, currency FROM price_zone WHERE performance_id = ? ORDER BY id")
                .param(performanceId)
                .query((rs, i) -> new PriceZoneView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getString(5)))
                .list();
    }
}
