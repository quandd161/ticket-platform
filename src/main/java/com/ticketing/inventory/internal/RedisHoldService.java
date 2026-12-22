package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.SalePhase;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * v3 — Redis là cổng trừ kho, Postgres là sổ cái ghi sau. Đường nóng không đụng Postgres:
 * API → Lua ({@link RedisStock}) → 201. Sau đó {@link EventRelay} → Kafka → {@link LedgerWriter} ghi DB theo lô.
 * <p>
 * Đánh đổi: 201 được trả trước khi hold nằm trong Postgres. AOF everysec nên Redis chết có thể mất tới ~1 giây hold
 * đã báo thành công (ADR-0002).
 */
@Service
@V3Only
class RedisHoldService implements Holds {

    /** Redis đã kết thúc hold mà DB vẫn ACTIVE quá lâu sau hạn: event đã mất, sửa thẳng ở DB. */
    private static final Duration LOST_EVENT_AFTER = Duration.ofMinutes(1);

    private final RedisStock stock;
    private final InventoryRepository repo;
    private final CampaignApi campaign;
    private final HoldReturns returns;
    private final InventoryProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    RedisHoldService(RedisStock stock, InventoryRepository repo, CampaignApi campaign, HoldReturns returns,
            InventoryProperties props, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.stock = stock;
        this.repo = repo;
        this.campaign = campaign;
        this.returns = returns;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    @Override
    public HoldResult holdGa(long userId, long performanceId, String idempotencyKey, long gaInventoryId, int quantity) {
        if (quantity <= 0) {
            throw BusinessException.invalid("quantity must be > 0");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS); // Redis và event lưu theo ms
        SalePhase phase;
        try {
            phase = campaign.openPhase(performanceId, now);
        } catch (BusinessException notOpen) {
            // Gửi lại request cũ sau giờ đóng bán vẫn phải nhận lại hold cũ.
            UUID old = stock.findReplay(userId, idempotencyKey).orElseThrow(() -> notOpen);
            return new HoldResult(get(old, userId), true);
        }
        Hold hold = new Hold(Ids.uuidV7(), performanceId, userId, phase.id(), Hold.Status.ACTIVE, idempotencyKey,
                now.plus(props.holdTtl()), now, List.of(new Hold.Item(null, gaInventoryId, quantity, null)));
        RedisStock.Reservation r = stock.reserve(hold, phase, now);
        if (r.outcome() == RedisStock.Outcome.NOT_LOADED) {
            var db = repo.stockOf(gaInventoryId).orElseThrow(() -> BusinessException.notFound("ga_inventory", gaInventoryId));
            stock.load(gaInventoryId, db.performanceId(), db.available());
            r = stock.reserve(hold, phase, now);
        }
        return switch (r.outcome()) {
            case OK -> {
                count("created");
                yield new HoldResult(hold, false);
            }
            case REPLAY -> new HoldResult(get(UUID.fromString(r.replayedHoldId()), userId), true);
            case SOLD_OUT -> {
                count("sold-out");
                throw new BusinessException(HttpStatus.CONFLICT, "sold-out", "Not enough tickets left");
            }
            case LIMIT_EXCEEDED -> {
                count("limit-exceeded");
                throw phase.limitExceeded();
            }
            case WRONG_PERFORMANCE -> throw BusinessException.invalid(
                    "ga_inventory " + gaInventoryId + " does not belong to performance " + performanceId);
            case NOT_LOADED -> throw new IllegalStateException("Redis stock vanished right after loading: " + gaInventoryId);
        };
    }

    /** Redis trước: hold vừa tạo có thể chưa tới DB. */
    @Override
    public Hold get(UUID holdId, long userId) {
        return stock.findHold(holdId).or(() -> repo.findHold(holdId))
                .filter(h -> h.userId() == userId)
                .orElseThrow(() -> BusinessException.notFound("hold", holdId));
    }

    @Override
    public void release(UUID holdId, long userId) {
        Hold hold = get(holdId, userId);
        switch (stock.end(hold, HoldEvent.Type.RELEASED)) {
            case OK -> countEnded("user", 1);
            case MISSING -> tx.executeWithoutResult(s -> { // hold tạo trước v3 hoặc Redis mất key: sửa DB, đối soát lo Redis
                if (repo.transitionFromActive(holdId, userId, Hold.Status.RELEASED)) {
                    returns.giveBack(List.of(holdId));
                    countEnded("user", 1);
                }
            });
            case NOT_ACTIVE -> { }
        }
    }

    /**
     * Duyệt hết hold quá hạn trong DB và kết thúc chúng ở Redis; DB đổi theo event. Hold vẫn ACTIVE trong DB cho tới khi
     * event tới, nên duyệt theo con trỏ thay vì đọc lại lô đầu.
     */
    @Override
    public int expireOverdue() {
        Instant now = clock.instant();
        int limit = props.sweeper().batchSize();
        int ended = 0;
        List<Hold> page;
        Hold after = null;
        do {
            page = repo.overdueGaHolds(now, after, limit);
            for (Hold h : page) {
                RedisStock.EndOutcome outcome = stock.end(h, HoldEvent.Type.EXPIRED);
                if (outcome == RedisStock.EndOutcome.OK) {
                    ended++;
                } else if (outcome == RedisStock.EndOutcome.MISSING || h.expiresAt().isBefore(now.minus(LOST_EVENT_AFTER))) {
                    // MISSING: hold tạo trước v3 hoặc Redis mất key → sẽ không có event nào, sửa DB ngay.
                    ended += expireInDb(h) ? 1 : 0;
                }
                after = h;
            }
        } while (page.size() == limit);
        if (ended > 0) {
            countEnded("expired", ended);
        }
        return ended;
    }

    private boolean expireInDb(Hold h) {
        return Boolean.TRUE.equals(tx.execute(s -> {
            boolean changed = repo.transitionFromActive(h.id(), h.userId(), Hold.Status.EXPIRED);
            if (changed) {
                returns.giveBack(List.of(h.id()));
            }
            return changed;
        }));
    }

    private void count(String outcome) {
        meters.counter("ticketing.hold.requests", "outcome", outcome, "strategy", "V3_REDIS_KAFKA").increment();
    }

    private void countEnded(String reason, int n) {
        meters.counter("ticketing.hold.releases", "reason", reason).increment(n);
    }
}
