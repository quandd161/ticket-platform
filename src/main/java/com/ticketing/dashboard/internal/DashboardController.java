package com.ticketing.dashboard.internal;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StoreQueryParameters;
import org.apache.kafka.streams.errors.InvalidStateStoreException;
import org.apache.kafka.streams.state.QueryableStoreTypes;
import org.apache.kafka.streams.state.ReadOnlyKeyValueStore;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.kafka.config.StreamsBuilderFactoryBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.dashboard.internal.Totals.Sales;
import com.ticketing.dashboard.internal.Totals.Tickets;
import com.ticketing.identity.ForOrganizers;
import com.ticketing.identity.OrganizerLookup;
import com.ticketing.identity.OrganizerScope;
import com.ticketing.shared.BusinessException;

/** Mọi câu trả lời lấy từ bảng tại chỗ: không DB, không gọi mạng, nên hỏi mỗi giây cũng rẻ. */
@RestController
class DashboardController implements OrganizerLookup {

    private static final int MAX_LISTED = 100;

    private final StreamsBuilderFactoryBean streams;
    private final Clock clock;

    DashboardController(StreamsBuilderFactoryBean streams, Clock clock) {
        this.streams = streams;
        this.clock = clock;
    }

    /** @param sourceAliveAt lần cuối thấy core còn gửi thay đổi. Cũ hơn vài chu kỳ heartbeat thì số liệu đang đứng */
    record Overview(Instant sourceAliveAt, List<Summary> performances) {
    }

    record Summary(long performanceId, String event, String venue, Instant startsAt, long orders, long revenue, long discount, long ticketsIssued,
            long checkedIn, long revoked) {
    }

    record Detail(Instant sourceAliveAt, Summary summary, List<Zone> zones, List<Minute> minutes) {
    }

    record Zone(long priceZoneId, String name, Long price, long issued, long checkedIn, long revoked) {
    }

    record Minute(Instant minute, long orders, long revenue) {
    }

    @ForOrganizers
    @GetMapping("/api/admin/dashboard/performances")
    Overview overview(OrganizerScope scope) {
        List<Summary> all = new ArrayList<>();
        try (var rows = this.<Totals>store(DashboardTopology.PERFORMANCES).all()) {
            rows.forEachRemaining(kv -> {
                long id = Long.parseLong(kv.key);
                if (scope.covers(Kind.PERFORMANCE, id)) {
                    all.add(summary(id, kv.value));
                }
            });
        }
        return new Overview(sourceAliveAt(), all.stream().sorted(Comparator.comparingLong(Summary::revenue).reversed()
                .thenComparing(Comparator.comparingLong(Summary::performanceId).reversed())).limit(MAX_LISTED).toList());
    }

    /** @param minutes số phút gần nhất; phút không bán được gì thì không có trong danh sách */
    @ForOrganizers
    @GetMapping("/api/admin/dashboard/performances/{performanceId}")
    Detail detail(@PathVariable("performanceId") long id, @RequestParam(defaultValue = "60") int minutes) {
        Totals totals = this.<Totals>store(DashboardTopology.PERFORMANCES).get(Long.toString(id));
        if (totals == null) {
            if (reference("performance", id, Rows.Performance.class).isEmpty()) {
                throw BusinessException.notFound("performance", id);
            }
            totals = new Totals(null, null); // chưa bán vé nào
        }
        List<Zone> zones = totals.tickets().zones().entrySet().stream().map(z -> {
            var info = reference("price_zone", z.getKey(), Rows.PriceZone.class);
            return new Zone(z.getKey(), info.map(Rows.PriceZone::name).orElse(null), info.map(Rows.PriceZone::price).orElse(null),
                    z.getValue().issued(), z.getValue().checkedIn(), z.getValue().revoked());
        }).toList();
        return new Detail(sourceAliveAt(), summary(id, totals), zones, lastMinutes(id, Math.clamp(minutes, 1, 1440)));
    }

    private List<Minute> lastMinutes(long id, int minutes) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MINUTES);
        List<Minute> found = new ArrayList<>();
        try (var rows = this.<Sales>store(DashboardTopology.MINUTES).range(DashboardTopology.minuteKey(id, now.minus(minutes - 1, ChronoUnit.MINUTES)),
                DashboardTopology.minuteKey(id, now.plus(1, ChronoUnit.MINUTES)))) { // đồng hồ của Postgres có thể nhanh hơn một chút
            while (rows.hasNext()) {
                KeyValue<String, Sales> kv = rows.next();
                if (kv.value.orders() != 0) {
                    found.add(new Minute(Instant.parse(kv.key.substring(kv.key.indexOf('|') + 1)), kv.value.orders(), kv.value.revenue()));
                }
            }
        }
        return found;
    }

    private Summary summary(long id, Totals t) {
        var performance = reference("performance", id, Rows.Performance.class);
        var zones = t.tickets().zones().values();
        return new Summary(id, performance.flatMap(p -> reference("event", p.eventId(), Rows.Event.class)).map(Rows.Event::name).orElse(null),
                performance.flatMap(p -> reference("venue", p.venueId(), Rows.Venue.class)).map(Rows.Venue::name).orElse(null),
                performance.map(Rows.Performance::startsAt).orElse(null), t.sales().orders(), t.sales().revenue(), t.sales().discount(),
                zones.stream().mapToLong(Tickets.Zone::issued).sum(), zones.stream().mapToLong(Tickets.Zone::checkedIn).sum(),
                zones.stream().mapToLong(Tickets.Zone::revoked).sum());
    }

    /** Bảng tại chỗ theo sau core một chút: vừa giao sự kiện cho ban khác thì đôi giây sau mới đổi. */
    @Override
    public Optional<Long> organizerOf(Kind kind, long id) {
        return switch (kind) {
            case EVENT -> reference("event", id, Rows.Event.class).map(Rows.Event::organizerId);
            case PERFORMANCE -> reference("performance", id, Rows.Performance.class).flatMap(p -> organizerOf(Kind.EVENT, p.eventId()));
            case PRICE_ZONE -> Optional.empty();
            case ORGANIZER -> Optional.of(id);
        };
    }

    private Instant sourceAliveAt() {
        return reference("heartbeat", 1, Rows.Heartbeat.class).map(Rows.Heartbeat::at).orElse(null);
    }

    private <T> Optional<T> reference(String store, long id, Class<T> type) {
        return Optional.ofNullable(type.cast(store(store).get(DashboardTopology.rowKey(id))));
    }

    private <T> ReadOnlyKeyValueStore<String, T> store(String name) {
        KafkaStreams running = streams.getKafkaStreams();
        try {
            if (running != null) {
                return running.store(StoreQueryParameters.fromNameAndType(name, QueryableStoreTypes.<String, T>keyValueStore()));
            }
        } catch (InvalidStateStoreException | IllegalStateException e) {
            // chưa nạp xong, hoặc đang khởi động lại (DashboardConfig)
        }
        throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "dashboard-loading", "The dashboard is still loading its data");
    }

    /** Trang HTML không chứa số liệu; số liệu lấy qua API ở trên, có kiểm tra quyền admin. */
    @GetMapping(path = { "/", "/dashboard" }, produces = MediaType.TEXT_HTML_VALUE)
    Resource page() {
        return new ClassPathResource("dashboard/index.html");
    }
}
