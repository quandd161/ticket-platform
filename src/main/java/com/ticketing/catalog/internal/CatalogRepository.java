package com.ticketing.catalog.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.catalog.PriceChange;
import com.ticketing.catalog.PriceZoneInfo;
import com.ticketing.catalog.internal.CatalogDtos.EventSummary;
import com.ticketing.catalog.internal.CatalogDtos.EventView;
import com.ticketing.catalog.internal.CatalogDtos.GatePerformance;
import com.ticketing.catalog.internal.CatalogDtos.ListedStatus;
import com.ticketing.catalog.internal.CatalogDtos.PerformanceSummary;
import com.ticketing.catalog.internal.CatalogDtos.ZoneName;
import com.ticketing.catalog.internal.CatalogDtos.SectionKind;
import com.ticketing.catalog.internal.CatalogDtos.SectionView;
import com.ticketing.catalog.internal.CatalogDtos.VenueView;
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

    List<VenueView> venues(int limit) {
        var found = new LinkedHashMap<Long, VenueView>();
        jdbc.sql("""
                SELECT v.id, v.name, v.city, s.id, s.code, s.name, s.kind, s.capacity
                FROM (SELECT id, name, city FROM venue ORDER BY id DESC LIMIT ?) v JOIN section s ON s.venue_id = v.id ORDER BY v.id DESC, s.id""")
                .param(limit)
                .query(rs -> {
                    long id = rs.getLong(1);
                    if (!found.containsKey(id)) {
                        found.put(id, new VenueView(id, rs.getString(2), rs.getString(3), new ArrayList<>()));
                    }
                    found.get(id).sections().add(new SectionView(rs.getLong(4), rs.getString(5), rs.getString(6), SectionKind.valueOf(rs.getString(7)), rs.getInt(8)));
                });
        return List.copyOf(found.values());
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

    long insertEvent(String name, String description, String organizer, Long organizerId) {
        return jdbc.sql("INSERT INTO event (name, description, organizer, organizer_id, status) VALUES (?, ?, ?, ?, 'PUBLISHED') RETURNING id")
                .params(name, description, organizer, organizerId).query(Long.class).single();
    }

    /** @param name tên người mua đọc; null = giữ tên cũ. @return false nếu không có sự kiện này */
    boolean assign(long eventId, Long organizerId, String name) {
        return jdbc.sql("UPDATE event SET organizer_id = ?, organizer = coalesce(?, organizer) WHERE id = ?").params(organizerId, name, eventId).update() == 1;
    }

    /** @param organizerId null = của mọi ban tổ chức */
    List<EventSummary> events(ListedStatus status, Long organizerId, long beforeId, Instant now, int limit) {
        var params = new ArrayList<Object>(List.of(Timestamp.from(now), status.name(), beforeId));
        if (organizerId != null) {
            params.add(organizerId);
        }
        params.add(limit);
        return jdbc.sql("""
                SELECT e.id, e.name, e.organizer, e.status,
                       (SELECT min(p.starts_at) FROM performance p
                        WHERE p.event_id = e.id AND p.starts_at > ? AND p.status <> 'CANCELLED')
                FROM event e WHERE e.status = ? AND e.id < ?%s ORDER BY e.id DESC LIMIT ?""".formatted(organizerId == null ? "" : " AND e.organizer_id = ?"))
                .params(params)
                .query((rs, i) -> {
                    Timestamp next = rs.getTimestamp(5);
                    return new EventSummary(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            next == null ? null : next.toInstant());
                })
                .list();
    }

    /** @param organizerId null = của mọi ban tổ chức */
    List<GatePerformance> performancesBetween(Instant from, Instant to, Long organizerId, int limit) {
        return jdbc.sql("""
                SELECT p.id, e.name, v.name, p.starts_at, p.status FROM performance p JOIN event e ON e.id = p.event_id JOIN venue v ON v.id = p.venue_id
                WHERE p.starts_at BETWEEN ? AND ? AND (?::bigint IS NULL OR e.organizer_id = ?) ORDER BY p.starts_at, p.id LIMIT ?""")
                .params(Arrays.asList(Timestamp.from(from), Timestamp.from(to), organizerId, organizerId, limit))
                .query((rs, i) -> new GatePerformance(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getString(5))).list();
    }

    Optional<EventView> event(long id) {
        return jdbc.sql("SELECT id, name, description, organizer, status, organizer_id FROM event WHERE id = ?")
                .param(id)
                .query((rs, i) -> new EventView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), List.of(), rs.getObject(6, Long.class)))
                .optional()
                .map(e -> new EventView(e.id(), e.name(), e.description(), e.organizer(), e.status(),
                        performancesOf(e.id()), e.organizerId()));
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
                SELECT p.id, e.name, v.name, p.starts_at, p.status = 'CANCELLED' FROM performance p JOIN event e ON e.id = p.event_id JOIN venue v ON v.id = p.venue_id
                WHERE p.id = ?""").param(id)
                .query((rs, i) -> new PerformanceInfo(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getBoolean(5)))
                .optional();
    }

    boolean cancelPerformance(long id, Instant startsAt) {
        return jdbc.sql("UPDATE performance SET status = 'CANCELLED' WHERE id = ? AND starts_at = ? AND status <> 'CANCELLED'")
                .params(id, Timestamp.from(startsAt)).update() == 1;
    }

    boolean movePerformance(long id, Instant from, Instant to) {
        return jdbc.sql("UPDATE performance SET starts_at = ? WHERE id = ? AND starts_at = ? AND status <> 'CANCELLED'")
                .params(Timestamp.from(to), id, Timestamp.from(from)).update() == 1;
    }

    long eventOfPerformance(long performanceId) {
        return jdbc.sql("SELECT event_id FROM performance WHERE id = ?").param(performanceId).query(Long.class).single();
    }

    /** Khu giá và số vé theo sức chứa của khu có ghế; vé đứng do inventory biết. */
    Optional<PriceZoneInfo> priceZone(long id) {
        return jdbc.sql("SELECT performance_id, price FROM price_zone WHERE id = ?").param(id)
                .query((rs, i) -> new PriceZoneInfo(id, rs.getLong(1), rs.getLong(2), 0)).optional();
    }

    int capacity(Collection<Long> sectionIds) {
        return jdbc.sql("SELECT coalesce(sum(capacity), 0) FROM section WHERE id = ANY(?)").param(new SqlArrayValue("bigint", sectionIds.toArray()))
                .query(Integer.class).single();
    }

    List<PriceChange> priceChanges(long performanceId) {
        return jdbc.sql("""
                SELECT c.price_zone_id, c.effective_at, c.price, c.reason FROM price_change c JOIN price_zone z ON z.id = c.price_zone_id
                WHERE z.performance_id = ? ORDER BY c.effective_at DESC, c.price_zone_id LIMIT 1000""").param(performanceId)
                .query((rs, i) -> new PriceChange(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getLong(3), rs.getString(4))).list();
    }

    List<ZoneName> zoneNames(long performanceId) {
        return jdbc.sql("SELECT id, code, name FROM price_zone WHERE performance_id = ? ORDER BY id").param(performanceId)
                .query((rs, i) -> new ZoneName(rs.getLong(1), rs.getString(2), rs.getString(3))).list();
    }
}
