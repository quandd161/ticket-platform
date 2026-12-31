package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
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
    private final QuotaCounter quotas;
    private final InventoryProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    RedisHoldService(RedisStock stock, InventoryRepository repo, CampaignApi campaign, HoldReturns returns, QuotaCounter quotas,
            InventoryProperties props, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.stock = stock;
        this.repo = repo;
        this.campaign = campaign;
        this.returns = returns;
        this.quotas = quotas;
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
            phase = campaign.openPhase(performanceId, userId, now);
        } catch (BusinessException notOpen) {
            // Gửi lại request cũ sau giờ đóng bán vẫn phải nhận lại hold cũ.
            UUID old = stock.findReplay(userId, idempotencyKey).orElseThrow(() -> notOpen);
            return new HoldResult(get(old, userId), true);
        }
        if (RedisStock.quotaMayBeForgotten(phase, props.holdTtl(), now) && quotas.wouldExceed(userId, phase, quantity)) {
            UUID old = stock.findReplay(userId, idempotencyKey).orElseThrow(() -> {
                count("limit-exceeded");
                return phase.limitExceeded();
            });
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
    public Optional<Hold> find(UUID holdId) {
        return stock.findHold(holdId).or(() -> repo.findHold(holdId));
    }

    @Override
    public void release(UUID holdId, long userId) {
        release(get(holdId, userId), true);
    }

    @Override
    public void releaseCheckedOut(UUID holdId) {
        find(holdId).ifPresent(h -> release(h, false));
    }

    private void release(Hold hold, boolean byUser) {
        UUID id = hold.id();
        // Hold ghế chỉ nằm trong Postgres.
        switch (hold.seated() ? RedisStock.EndOutcome.MISSING : stock.end(hold, HoldEvent.Type.RELEASED, byUser)) {
            case OK -> countEnded("user", 1);
            case MISSING -> { // hold tạo trước v3 hoặc Redis mất key: sửa DB, đối soát lo Redis
                boolean released = Boolean.TRUE.equals(tx.execute(s -> {
                    boolean changed = byUser ? repo.releaseByUser(id) : repo.transitionFromActive(id, Hold.Status.RELEASED);
                    if (changed) {
                        returns.giveBack(List.of(id));
                    }
                    return changed;
                }));
                if (released) {
                    giveBackSeatQuota(hold);
                    countEnded("user", 1);
                } else if (byUser && repo.isInCheckout(id)) {
                    throw Holds.inCheckout();
                }
            }
            case IN_CHECKOUT -> throw Holds.inCheckout();
            case NOT_ACTIVE -> { }
        }
    }

    @Override
    public Checkout beginCheckout(UUID holdId, long userId, UUID proposedOrderId) {
        Hold hold = get(holdId, userId);
        Instant now = clock.instant();
        var mark = stock.beginCheckout(holdId, proposedOrderId, now);
        UUID orderId = switch (mark.outcome()) {
            case OK -> mark.orderId();
            case MISSING -> repo.beginCheckout(holdId, proposedOrderId, now).orElseThrow(Holds::expired);
            case NOT_ACTIVE, IN_CHECKOUT -> throw Holds.expired();
        };
        return new Checkout(hold, orderId);
    }

    /**
     * Chỉ bán hold đã nằm trong Postgres: trước đó {@link LedgerWriter} vẫn có thể từ chối nó, và user sẽ mất tiền mà
     * không có vé. Bình thường hold vào DB sau vài chục ms, sớm hơn nhiều so với lúc tiền về.
     * <p>
     * Ghi luôn vào Postgres, trong transaction của đơn, không chờ event: Redis failover có thể quên lần bán này cùng event của nó, và khi đó
     * sweeper sẽ trả một vé đã bán về kho. Postgres cũng có tiếng nói cuối: Redis vừa failover có thể còn giữ một hold đã trả vé.
     */
    @Override
    public boolean convert(UUID holdId) {
        Hold hold = find(holdId).orElseThrow(() -> BusinessException.notFound("hold", holdId));
        return switch (hold.seated() ? RedisStock.ConvertOutcome.MISSING : stock.convert(hold)) {
            case NOT_ACTIVE -> false;
            case OK, MISSING -> Boolean.TRUE.equals(tx.execute(s -> repo.convert(holdId)));
            case NOT_SETTLED -> throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "hold-not-settled",
                    "The hold is still being written, retry shortly");
        };
    }

    /** Vé đã bán luôn đã nằm trong Postgres (xem {@link #convert}), nên đọc hold ở đó. */
    @Override
    public void returnTicket(UUID ticketId, UUID holdId, Long seatId) {
        var standing = repo.findHold(holdId).filter(h -> !h.seated() && !h.items().isEmpty());
        if (standing.isPresent()) {
            stock.returnTicket(standing.get(), ticketId);
        } else {
            tx.execute(s -> returns.giveBackSold(ticketId, holdId, seatId, false)).ifPresent(stock::giveBackQuota);
        }
        countEnded("returned", 1);
    }

    /** Postgres còn ACTIVE thì hỏi Redis: transaction ghi lần bán có thể đã rollback, và event sẽ tới sau. */
    @Override
    public boolean isSold(UUID holdId) {
        Hold.Status inDb = repo.findHold(holdId).map(Hold::status).orElse(Hold.Status.ACTIVE);
        return inDb == Hold.Status.CONVERTED || inDb == Hold.Status.ACTIVE && Holds.super.isSold(holdId);
    }

    /**
     * Duyệt hết hold quá hạn trong DB và kết thúc chúng ở Redis; DB đổi theo event. Hold vẫn ACTIVE trong DB cho tới khi
     * event tới, nên duyệt theo con trỏ thay vì đọc lại lô đầu.
     */
    @Override
    public int expireOverdue(Instant now, Collection<UUID> keep) {
        int limit = props.sweeper().batchSize();
        int ended = 0;
        List<Hold> page;
        Hold after = null;
        do {
            page = repo.overdueGaHolds(now, keep, after, limit);
            for (Hold h : page) {
                RedisStock.EndOutcome outcome = stock.end(h, HoldEvent.Type.EXPIRED, false);
                if (outcome == RedisStock.EndOutcome.OK) {
                    ended++;
                } else if (outcome == RedisStock.EndOutcome.MISSING) {
                    // Hold tạo trước v3 hoặc Redis mất key → sẽ không có event nào, sửa DB ngay.
                    ended += endInDb(h, Hold.Status.EXPIRED) ? 1 : 0;
                } else if (h.expiresAt().isBefore(now.minus(LOST_EVENT_AFTER))) {
                    // Theo đúng kết cục ở Redis: vé đã bán (CONVERTED) không được quay lại kho.
                    Hold.Status end = stock.findHold(h.id()).map(Hold::status).orElse(Hold.Status.ACTIVE);
                    if (end != Hold.Status.ACTIVE) {
                        ended += endInDb(h, end) && end != Hold.Status.CONVERTED ? 1 : 0;
                    }
                }
                after = h;
            }
        } while (page.size() == limit);
        ended += expireSeats(now, keep, limit);
        if (ended > 0) {
            countEnded("expired", ended);
        }
        return ended;
    }

    private int expireSeats(Instant now, Collection<UUID> keep, int limit) {
        int total = 0;
        List<UUID> ids;
        do {
            ids = tx.execute(s -> {
                List<UUID> expired = repo.expireBatch(now, keep, true, limit);
                if (!expired.isEmpty()) {
                    returns.giveBack(expired);
                }
                return expired;
            });
            if (!ids.isEmpty()) {
                repo.quotasOf(ids).forEach(stock::giveBackQuota);
            }
            total += ids.size();
        } while (ids.size() == limit);
        return total;
    }

    /** Sau COMMIT. Chết trước bước này: Redis đếm thừa, user mất một phần giới hạn chứ không mua vượt được. */
    private void giveBackSeatQuota(Hold h) {
        if (h.seated() && h.salePhaseId() != null) {
            stock.giveBackQuota(Quota.toGiveBack(h.userId(), h.salePhaseId(), h.quantity()));
        }
    }

    private boolean endInDb(Hold h, Hold.Status to) {
        return Boolean.TRUE.equals(tx.execute(s -> {
            boolean changed = repo.transitionFromActive(h.id(), to);
            if (changed && to != Hold.Status.CONVERTED) {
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
