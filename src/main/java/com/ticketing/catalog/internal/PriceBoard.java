package com.ticketing.catalog.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.ticketing.catalog.Price;
import com.ticketing.catalog.internal.CatalogDtos.PriceList;
import com.ticketing.catalog.internal.CatalogDtos.PriceZoneView;
import com.ticketing.shared.BusinessException;

/**
 * Giá theo thời gian (ADR-0023). Giá mới chỉ có hiệu lực sau {@link #NOTICE}, và phải commit trước đó. Từ một luật này có được ba điều: giá của quá khứ
 * không bao giờ đổi, hai checkout song song không ra hai giá, và bản cache ngắn hơn {@code NOTICE} luôn đúng.
 */
@Component
class PriceBoard {

    /** Từ lúc quyết định giá tới lúc có hiệu lực. */
    static final Duration NOTICE = Duration.ofSeconds(2);
    /** Commit phải xong trước giờ hiệu lực ít nhất chừng này. Cộng với tuổi tối đa của cache không được vượt {@link #NOTICE}. */
    private static final Duration COMMIT_MARGIN = Duration.ofSeconds(1);
    private static final Duration CACHE = Duration.ofSeconds(1);
    /** Người mua trả giá thấp nhất trong chừng này trước lúc giữ vé, nên giá tăng lúc họ đang chọn vé thì không ảnh hưởng tới họ. */
    static final Duration PROTECTION = Duration.ofSeconds(60);

    private record Change(Instant effectiveAt, long price) {
    }

    /** @param changes tăng dần theo giờ: thay đổi đang có hiệu lực lúc đọc (nếu có) và những thay đổi sắp tới */
    private record Zone(PriceZoneView base, List<Change> changes) {

        PriceZoneView at(Instant now) {
            long price = base.price();
            for (Change c : changes) {
                if (!c.effectiveAt().isAfter(now)) {
                    price = c.price();
                }
            }
            return new PriceZoneView(base.id(), base.code(), base.name(), price, base.basePrice(), base.currency());
        }
    }

    private record Loaded(Instant at, List<Zone> zones) {
    }

    private final JdbcClient jdbc;
    private final Clock clock;
    private final ConcurrentMap<Long, Loaded> cache = new ConcurrentHashMap<>();

    PriceBoard(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Giá đang hiện cho mọi người. Không có khu giá nào nếu không có suất diễn này. */
    PriceList current(long performanceId) {
        Loaded found = cache.get(performanceId);
        if (found == null || expired(found)) {
            // Mỗi suất diễn chỉ một luồng đọc DB, các luồng khác chờ kết quả
            found = cache.compute(performanceId, (id, old) -> {
                if (old != null && !expired(old)) {
                    return old;
                }
                Loaded fresh = new Loaded(clock.instant(), load(id));
                return fresh.zones().isEmpty() ? null : fresh;
            });
        }
        // Lấy giờ sau khi có dữ liệu: dữ liệu chỉ có giá từ lúc được đọc trở đi
        Instant now = clock.instant();
        return new PriceList(performanceId, found == null ? List.of() : found.zones().stream().map(z -> z.at(now)).toList(), now);
    }

    private boolean expired(Loaded l) {
        return l.at().plus(CACHE).isBefore(clock.instant());
    }

    /** OFFSET 0 để Postgres tìm mốc một lần rồi vào thẳng index; không có nó thì mỗi lần nạp đọc cả lịch sử giá. */
    private List<Zone> load(long performanceId) {
        Map<Long, Zone> zones = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT z.id, z.code, z.name, z.price, z.currency, c.effective_at, c.price
                FROM price_zone z LEFT JOIN LATERAL (SELECT effective_at, price FROM price_change WHERE price_zone_id = z.id AND effective_at >= coalesce(
                    (SELECT max(effective_at) FROM price_change WHERE price_zone_id = z.id AND effective_at <= ?), '-infinity') OFFSET 0) c ON true
                WHERE z.performance_id = ? ORDER BY z.id, c.effective_at""")
                .params(Timestamp.from(clock.instant()), performanceId)
                .query(rs -> {
                    var base = new PriceZoneView(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong(4), rs.getString(5));
                    var changes = zones.computeIfAbsent(base.id(), id -> new Zone(base, new ArrayList<>())).changes();
                    if (rs.getTimestamp(6) != null) {
                        changes.add(new Change(rs.getTimestamp(6).toInstant(), rs.getLong(7)));
                    }
                });
        return List.copyOf(zones.values());
    }

    /** Giá phải trả cho vé giữ lúc {@code heldAt}. Đọc thẳng DB: đây là tiền thật. */
    Map<Long, Price> payable(Collection<Long> zoneIds, Instant heldAt) {
        var from = Timestamp.from(heldAt.minus(PROTECTION));
        return jdbc.sql("""
                SELECT z.id, z.currency, least(
                    coalesce((SELECT price FROM price_change WHERE price_zone_id = z.id AND effective_at <= ? ORDER BY effective_at DESC LIMIT 1), z.price),
                    (SELECT min(price) FROM price_change WHERE price_zone_id = z.id AND effective_at > ? AND effective_at <= ?))
                FROM price_zone z WHERE z.id = ANY(?)""")
                .params(from, from, Timestamp.from(heldAt), new SqlArrayValue("bigint", zoneIds.toArray()))
                .query((rs, i) -> Map.entry(rs.getLong(1), new Price(rs.getLong(3), rs.getString(2)))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Giá mới nhất đã quyết định. */
    long latest(long zoneId) {
        return jdbc.sql("""
                SELECT coalesce((SELECT price FROM price_change WHERE price_zone_id = z.id ORDER BY effective_at DESC LIMIT 1), z.price)
                FROM price_zone z WHERE z.id = ?""").param(zoneId).query(Long.class).optional()
                .orElseThrow(() -> BusinessException.notFound("price zone", zoneId));
    }

    /** Khoá khu giá tới hết transaction, để các lần đổi giá của nó nối tiếp nhau. */
    void lock(long zoneId) {
        jdbc.sql("SELECT id FROM price_zone WHERE id = ? FOR UPDATE").param(zoneId).query(Long.class).optional();
    }

    /** Khu giá phải đang bị khoá. @return giờ có hiệu lực */
    Instant append(long zoneId, long price, String reason) {
        // Hai lần đổi sát nhau không được trùng giờ
        Instant last = jdbc.sql("SELECT max(effective_at) FROM price_change WHERE price_zone_id = ?").param(zoneId)
                .query((rs, i) -> rs.getTimestamp(1) == null ? Instant.EPOCH : rs.getTimestamp(1).toInstant()).single();
        Instant soonest = clock.instant().plus(NOTICE).truncatedTo(ChronoUnit.MILLIS).plusMillis(1);
        Instant effectiveAt = soonest.isAfter(last) ? soonest : last.plusMillis(1);
        jdbc.sql("INSERT INTO price_change (price_zone_id, effective_at, price, reason) VALUES (?, ?, ?, ?)")
                .params(zoneId, Timestamp.from(effectiveAt), price, reason).update();
        // Transaction chạy quá lâu thì bỏ: giá không được có hiệu lực trước khi mọi người thấy nó
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                if (clock.instant().plus(COMMIT_MARGIN).isAfter(effectiveAt)) {
                    throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "price-change-too-slow", "The price was not changed, retry");
                }
            }
        });
        return effectiveAt;
    }
}
