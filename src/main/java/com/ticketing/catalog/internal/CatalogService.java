package com.ticketing.catalog.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.catalog.Price;
import com.ticketing.catalog.internal.CatalogDtos.CreateEvent;
import com.ticketing.catalog.internal.CatalogDtos.CreatePerformance;
import com.ticketing.catalog.internal.CatalogDtos.CreateVenue;
import com.ticketing.catalog.internal.CatalogDtos.EventPage;
import com.ticketing.catalog.internal.CatalogDtos.EventView;
import com.ticketing.catalog.internal.CatalogDtos.GatePerformance;
import com.ticketing.catalog.internal.CatalogDtos.ListedStatus;
import com.ticketing.catalog.internal.CatalogDtos.PerformanceView;
import com.ticketing.catalog.internal.CatalogDtos.PriceZoneSpec;
import com.ticketing.catalog.internal.CatalogDtos.SectionKind;
import com.ticketing.catalog.internal.CatalogDtos.SectionSpec;
import com.ticketing.catalog.internal.CatalogDtos.SectionView;
import com.ticketing.catalog.internal.CatalogDtos.VenueView;
import com.ticketing.campaign.CampaignApi;
import com.ticketing.catalog.PriceChange;
import com.ticketing.catalog.PriceZoneInfo;
import com.ticketing.catalog.internal.CatalogDtos.PriceList;
import com.ticketing.identity.Organizers;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.shared.BusinessException;

@Service
class CatalogService implements CatalogApi {

    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);
    private static final int MAX_SEATS = 200_000;

    private final CatalogRepository repo;
    private final PriceBoard prices;
    private final InventoryApi inventory;
    private final CampaignApi campaign;
    private final Organizers organizers;
    private final Clock clock;

    CatalogService(CatalogRepository repo, PriceBoard prices, InventoryApi inventory, CampaignApi campaign, Organizers organizers, Clock clock) {
        this.repo = repo;
        this.prices = prices;
        this.inventory = inventory;
        this.campaign = campaign;
        this.organizers = organizers;
        this.clock = clock;
    }

    List<VenueView> venues() {
        return repo.venues(200);
    }

    private static void require(String text, String what) {
        if (text == null || text.isBlank()) {
            throw BusinessException.invalid(what + " is required");
        }
    }

    @Transactional
    VenueView createVenue(CreateVenue req) {
        require(req.name(), "venue name");
        require(req.city(), "city");
        if (req.sections() == null || req.sections().isEmpty()) {
            throw BusinessException.invalid("venue needs at least one section");
        }
        var codes = new HashSet<String>();
        for (SectionSpec s : req.sections()) {
            require(s.name(), "section name");
            if (s.kind() == null || s.code() == null || s.code().isBlank() || !codes.add(s.code())) {
                throw BusinessException.invalid("each section needs a kind and its own code");
            }
        }
        long venueId = repo.insertVenue(req.name(), req.city());
        for (SectionSpec s : req.sections()) {
            if (s.kind() == SectionKind.GA) {
                if (s.capacity() == null || s.capacity() < 0) {
                    throw BusinessException.invalid("GA section " + s.code() + " needs capacity >= 0");
                }
                repo.insertSection(venueId, s.code(), s.name(), s.kind(), s.capacity());
            } else {
                if (s.rows() == null || s.seatsPerRow() == null || s.rows() <= 0 || s.seatsPerRow() <= 0) {
                    throw BusinessException.invalid("SEATED section " + s.code() + " needs rows and seatsPerRow > 0");
                }
                if ((long) s.rows() * s.seatsPerRow() > MAX_SEATS) { // gõ nhầm vài số 0 là sinh ra hàng tỉ dòng
                    throw BusinessException.invalid("SEATED section " + s.code() + " has more than " + MAX_SEATS + " seats");
                }
                long sectionId = repo.insertSection(venueId, s.code(), s.name(), s.kind(), s.rows() * s.seatsPerRow());
                repo.generateSeats(sectionId, s.rows(), s.seatsPerRow());
            }
        }
        return new VenueView(venueId, req.name(), req.city(), repo.sections(venueId));
    }

    long createEvent(CreateEvent req, Long organizerId) {
        require(req.name(), "event name");
        String organizer = organizerId == null ? req.organizer() : nameOf(organizerId);
        require(organizer, "organizer");
        return repo.insertEvent(req.name(), req.description(), organizer, organizerId);
    }

    EventView assign(long eventId, Long organizerId, long admin) {
        if (!repo.assign(eventId, organizerId, organizerId == null ? null : nameOf(organizerId))) {
            throw BusinessException.notFound("event", eventId);
        }
        log.warn("Admin {} gave event {} to organizer {}", admin, eventId, organizerId);
        return event(eventId);
    }

    private String nameOf(long organizerId) {
        return organizers.name(organizerId).orElseThrow(() -> BusinessException.notFound("organizer", organizerId));
    }

    /**
     * Mới nhất trước. Con trỏ thay cho số trang: trang sau không chậm dần, và không lặp khi có sự kiện mới chen vào.
     *
     * @param organizerId null = của mọi ban tổ chức
     */
    EventPage events(ListedStatus status, Long organizerId, Long after, int limit) {
        if (limit < 1 || limit > 100) {
            throw BusinessException.invalid("limit must be between 1 and 100");
        }
        var found = repo.events(status, organizerId, after == null ? Long.MAX_VALUE : after, clock.instant(), limit + 1);
        if (found.size() <= limit) {
            return new EventPage(found, null);
        }
        var items = found.subList(0, limit);
        return new EventPage(items, items.getLast().id());
    }

    /** @param organizerId null = của mọi ban tổ chức */
    List<GatePerformance> atTheGate(Long organizerId) {
        Instant now = clock.instant();
        return repo.performancesBetween(now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(30)), organizerId, 200);
    }

    EventView event(long id) {
        return repo.event(id).orElseThrow(() -> BusinessException.notFound("event", id));
    }

    /** Tạo suất diễn + khu giá + khởi tạo kho (ghế / vé đứng) trong một transaction. */
    @Transactional
    PerformanceView createPerformance(CreatePerformance req) {
        if (req.startsAt() == null || req.priceZones() == null || req.priceZones().isEmpty()) {
            throw BusinessException.invalid("startsAt and at least one price zone are required");
        }
        for (PriceZoneSpec z : req.priceZones()) {
            require(z.name(), "price zone name");
            if (z.code() == null || z.price() < 0 || z.sectionCodes() == null || z.sectionCodes().isEmpty()) {
                throw BusinessException.invalid("each price zone needs a code, a price >= 0 and at least one section");
            }
        }
        repo.event(req.eventId()).orElseThrow(() -> BusinessException.notFound("event", req.eventId()));
        if (!repo.venueExists(req.venueId())) {
            throw BusinessException.notFound("venue", req.venueId());
        }
        Map<String, SectionView> sectionsByCode = new HashMap<>();
        repo.sections(req.venueId()).forEach(s -> sectionsByCode.put(s.code(), s));

        long performanceId = repo.insertPerformance(req.eventId(), req.venueId(), req.startsAt());
        Set<String> assigned = new HashSet<>();
        for (PriceZoneSpec z : req.priceZones()) {
            long zoneId = repo.insertPriceZone(performanceId, z.code(), z.name(), z.price());
            for (String code : z.sectionCodes()) {
                SectionView section = sectionsByCode.get(code);
                if (section == null) {
                    throw BusinessException.invalid("unknown section " + code);
                }
                if (!assigned.add(code)) {
                    throw BusinessException.invalid("section " + code + " assigned to more than one price zone");
                }
                if (section.kind() == SectionKind.GA) {
                    inventory.initializeGa(performanceId, section.id(), zoneId, section.capacity());
                } else {
                    inventory.initializeSeats(performanceId, section.id(), zoneId, repo.seatPositions(section.id()));
                }
            }
        }
        return performance(performanceId);
    }

    @Override
    public Map<Long, Price> prices(Collection<Long> priceZoneIds, Instant heldAt) {
        return prices.payable(priceZoneIds, heldAt);
    }

    @Override
    public Optional<PriceZoneInfo> priceZone(long priceZoneId) {
        return repo.priceZone(priceZoneId).map(z -> {
            var seated = inventory.seatedSections(z.performanceId()).entrySet().stream().filter(e -> e.getValue() == priceZoneId).map(Map.Entry::getKey).toList();
            int standing = inventory.gaAvailability(z.performanceId()).stream().filter(g -> g.priceZoneId() == priceZoneId).mapToInt(g -> g.total()).sum();
            return new PriceZoneInfo(priceZoneId, z.performanceId(), prices.latest(priceZoneId), standing + repo.capacity(seated));
        });
    }

    @Override
    public long latestPrice(long priceZoneId) {
        return prices.latest(priceZoneId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Instant> changePrice(long priceZoneId, long price, String reason) {
        prices.lock(priceZoneId);
        if (prices.latest(priceZoneId) == price) {
            return Optional.empty();
        }
        return Optional.of(prices.append(priceZoneId, price, reason));
    }

    @Override
    public List<PriceChange> priceChanges(long performanceId) {
        return repo.priceChanges(performanceId);
    }

    PriceList priceList(long performanceId) {
        var list = prices.current(performanceId);
        if (list.priceZones().isEmpty()) {
            throw BusinessException.notFound("performance", performanceId);
        }
        return list;
    }

    @Override
    public Optional<PerformanceInfo> performanceInfo(long performanceId) {
        return repo.performanceInfo(performanceId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean cancelPerformance(long performanceId, Instant startsAt) {
        return repo.cancelPerformance(performanceId, startsAt);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean movePerformance(long performanceId, Instant from, Instant to) {
        return repo.movePerformance(performanceId, from, to);
    }

    PerformanceView performance(long id) {
        var p = repo.performance(id).orElseThrow(() -> BusinessException.notFound("performance", id));
        return new PerformanceView(p.id(), repo.eventOfPerformance(id), p.venueId(), p.startsAt(), p.status(),
                prices.current(id).priceZones(), inventory.gaAvailability(id), campaign.phases(id),
                clock.instant());
    }
}
