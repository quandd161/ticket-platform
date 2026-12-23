package com.ticketing.pricing.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PriceZoneInfo;
import com.ticketing.order.OrderApi;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.MeterRegistry;

/** Giá động (ADR-0023). */
@Service
class PricingService {

    private static final Logger log = LoggerFactory.getLogger(PricingService.class);

    private final PricingRepository repo;
    private final CatalogApi catalog;
    private final OrderApi orders;
    private final CampaignApi campaign;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    PricingService(PricingRepository repo, CatalogApi catalog, OrderApi orders, CampaignApi campaign, TransactionTemplate tx, Clock clock,
            MeterRegistry meters) {
        this.repo = repo;
        this.catalog = catalog;
        this.orders = orders;
        this.campaign = campaign;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    record RuleSpec(Long minPrice, Long maxPrice, Integer maxStepPercent, Integer intervalSeconds, Instant sellOutBy) {
    }

    /** Đặt hoặc sửa luật. Sửa luật giữ nguyên mốc đo tốc độ bán. */
    PricingRule save(long priceZoneId, RuleSpec spec) {
        if (spec.minPrice() == null || spec.maxPrice() == null || spec.sellOutBy() == null || spec.minPrice() <= 0 || spec.maxPrice() < spec.minPrice()) {
            throw BusinessException.invalid("minPrice > 0, maxPrice >= minPrice and sellOutBy are required");
        }
        int step = spec.maxStepPercent() == null ? 10 : spec.maxStepPercent();
        int interval = spec.intervalSeconds() == null ? 60 : spec.intervalSeconds();
        if (step < 1 || step > 50 || interval < 1) {
            throw BusinessException.invalid("maxStepPercent must be 1 to 50 and intervalSeconds at least 1");
        }
        Instant now = clock.instant();
        if (!spec.sellOutBy().isAfter(now)) {
            throw BusinessException.invalid("sellOutBy must be in the future");
        }
        PriceZoneInfo zone = zone(priceZoneId);
        if (zone.price() < spec.minPrice() || zone.price() > spec.maxPrice()) {
            throw new BusinessException(HttpStatus.CONFLICT, "price-out-of-range", "The current price is " + zone.price() + ", change it first");
        }
        long sold = orders.demand(zone.performanceId()).getOrDefault(priceZoneId, 0L);
        repo.save(new PricingRule(priceZoneId, zone.performanceId(), zone.capacity(), spec.minPrice(), spec.maxPrice(), step, interval, spec.sellOutBy(), now, sold));
        return repo.find(priceZoneId).orElseThrow();
    }

    void remove(long priceZoneId) {
        repo.delete(priceZoneId);
    }

    /** Ban tổ chức tự đặt giá. Luật đang chạy thì vẫn phải nằm trong khoảng của luật, và lần sau tính tiếp từ giá này. */
    Optional<Instant> setPrice(long priceZoneId, long price) {
        zone(priceZoneId);
        if (price < 0) {
            throw BusinessException.invalid("price must be >= 0");
        }
        return tx.execute(status -> {
            repo.find(priceZoneId).filter(r -> price < r.minPrice() || price > r.maxPrice()).ifPresent(r -> {
                throw new BusinessException(HttpStatus.CONFLICT, "price-out-of-range", "The pricing rule allows " + r.minPrice() + " to " + r.maxPrice());
            });
            return catalog.changePrice(priceZoneId, price, "manual");
        });
    }

    private PriceZoneInfo zone(long priceZoneId) {
        return catalog.priceZone(priceZoneId).orElseThrow(() -> BusinessException.notFound("price zone", priceZoneId));
    }

    @Scheduled(fixedDelayString = "${ticketing.pricing.tick}")
    void tick() {
        for (long zone : repo.due(clock.instant())) {
            try {
                tx.executeWithoutResult(status -> repo.lockDue(zone, clock.instant()).ifPresent(this::run));
            } catch (RuntimeException e) {
                log.warn("Pricing of zone {} will be retried: {}", zone, e.toString());
            }
        }
    }

    private void run(PricingRule rule) {
        // Đếm đơn vừa checkout chứ không đợi trả tiền: tín hiệu trễ vài phút thì lúc mở bán trông như không ai mua, và giá bị hạ oan
        long sold = orders.demand(rule.performanceId()).getOrDefault(rule.priceZoneId(), 0L);
        Instant now = clock.instant();
        boolean open = campaign.phases(rule.performanceId()).stream().anyMatch(p -> p.isOpenAt(rule.lastRunAt()) && p.isOpenAt(now));
        repo.ran(rule.priceZoneId(), now, sold);
        if (!open || !rule.canDecide(sold, now)) {
            return; // chưa mở bán hết chu kỳ này: không ai mua là đương nhiên
        }
        long price = catalog.latestPrice(rule.priceZoneId());
        var decision = rule.decide(price, sold, now);
        catalog.changePrice(rule.priceZoneId(), decision.price(),
                String.format(Locale.ROOT, "pace %.2f, sold %d of %d", decision.pace(), sold, rule.capacity())).ifPresent(at -> {
                    meters.counter("ticketing.price-changes", "direction", decision.price() > price ? "up" : "down").increment();
                    log.info("Zone {}: {} -> {} at {}, pace {}", rule.priceZoneId(), price, decision.price(), at, decision.pace());
                });
    }
}
