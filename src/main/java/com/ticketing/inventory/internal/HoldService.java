package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.SalePhase;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import io.micrometer.core.instrument.MeterRegistry;

/** v0–v2c: giữ vé trực tiếp trong một transaction Postgres. */
@Service
@ConditionalOnExpression("'${ticketing.inventory.ga-strategy}' != 'V3_REDIS_KAFKA'")
class HoldService implements Holds {

    private static final int MAX_TX_ATTEMPTS = 4;
    /** Số lần chọn một bucket trước khi chuyển sang khoá mọi bucket (v2c). */
    private static final int MAX_BUCKET_PICKS = 2;

    /** User đã chạm giới hạn của đợt bán. Ném trong transaction để rollback cả hold. */
    private static final class LimitExceeded extends RuntimeException {
    }

    private final InventoryRepository repo;
    private final CampaignApi campaign;
    private final QuotaCounter quotaCounter;
    private final HoldReturns returns;
    private final GaReservationStrategy gaStrategy;
    private final InventoryProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    HoldService(InventoryRepository repo, CampaignApi campaign, QuotaCounter quotaCounter, HoldReturns returns,
            List<GaReservationStrategy> strategies, InventoryProperties props, TransactionTemplate tx, Clock clock,
            MeterRegistry meters) {
        this.repo = repo;
        this.campaign = campaign;
        this.quotaCounter = quotaCounter;
        this.returns = returns;
        Map<InventoryProperties.GaStrategy, GaReservationStrategy> byKind = strategies.stream()
                .collect(Collectors.toMap(GaReservationStrategy::kind, Function.identity()));
        this.gaStrategy = byKind.get(props.gaStrategy());
        if (gaStrategy == null) {
            throw new IllegalStateException("No GaReservationStrategy for " + props.gaStrategy());
        }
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
        var existing = repo.findHoldIdByIdempotencyKey(userId, idempotencyKey);
        if (existing.isPresent()) {
            return new HoldResult(repo.findHold(existing.get()).orElseThrow(), true);
        }
        long perfOfGa = repo.performanceOfGa(gaInventoryId)
                .orElseThrow(() -> BusinessException.notFound("ga_inventory", gaInventoryId));
        if (perfOfGa != performanceId) {
            throw BusinessException.invalid("ga_inventory " + gaInventoryId + " does not belong to performance " + performanceId);
        }

        Instant now = clock.instant();
        SalePhase phase = campaign.openPhase(performanceId, userId, now);
        Quota quota = new Quota(userId, phase.id(), quantity, phase.perUserLimit());
        UUID holdId = Ids.uuidV7();
        Placement placement = gaStrategy.plan(gaInventoryId, quantity);
        try {
            for (int attempt = 1; placement.kind() != Placement.Kind.SOLD_OUT; attempt++) {
                Placement target = placement;
                Hold hold = null;
                try {
                    hold = tx.execute(status -> {
                        Hold created = createHold(target, gaInventoryId, quota, commitsWithStock(status), bucketNo -> new Hold(holdId,
                                performanceId, userId, phase.id(), Hold.Status.ACTIVE, idempotencyKey,
                                now.plus(props.holdTtl()), now,
                                List.of(new Hold.Item(null, gaInventoryId, quantity, bucketNo))));
                        if (created == null) {
                            status.setRollbackOnly(); // không trừ được kho: bỏ cả hold đã INSERT lẫn lock
                        }
                        return created;
                    });
                } catch (PessimisticLockingFailureException e) {
                    // Deadlock: Postgres đã rollback toàn bộ → chạy lại an toàn.
                    countRetry("deadlock");
                    if (attempt >= MAX_TX_ATTEMPTS) {
                        throw e;
                    }
                    continue;
                }
                if (hold != null) {
                    countRequest("created");
                    return new HoldResult(hold, false);
                }
                if (target.kind() != Placement.Kind.BUCKET) {
                    break; // dòng duy nhất, hoặc đã khoá mọi bucket: hết vé thật
                }
                countRetry("bucket-empty");
                placement = attempt < MAX_BUCKET_PICKS ? gaStrategy.plan(gaInventoryId, quantity) : Placement.ALL_BUCKETS;
            }
        } catch (LimitExceeded e) {
            // Bản song song cùng Idempotency-Key có thể vừa chiếm hết quota: đó là replay, không phải vượt giới hạn.
            var winner = repo.findHoldIdByIdempotencyKey(userId, idempotencyKey);
            if (winner.isPresent()) {
                return new HoldResult(repo.findHold(winner.get()).orElseThrow(), true);
            }
            countRequest("limit-exceeded");
            throw phase.limitExceeded();
        } catch (DuplicateKeyException e) {
            // Hai request cùng Idempotency-Key chạy song song: request thua trả về hold của request thắng.
            UUID winner = repo.findHoldIdByIdempotencyKey(userId, idempotencyKey).orElseThrow(() -> e);
            return new HoldResult(repo.findHold(winner).orElseThrow(), true);
        }
        countRequest("sold-out");
        throw new BusinessException(HttpStatus.CONFLICT, "sold-out", "Not enough tickets left");
    }

    /**
     * Chạy trong transaction. Quota luôn lấy trước kho (cùng thứ tự khoá với {@link HoldReturns}).
     *
     * @param commit trừ kho và COMMIT trong một lượt gửi
     * @return null nếu không trừ được kho ở {@code target}
     */
    private Hold createHold(Placement target, long gaInventoryId, Quota quota, boolean commit, Function<Integer, Hold> newHold) {
        int quantity = quota.quantity();
        if (target.kind() == Placement.Kind.ALL_BUCKETS) {
            acquire(quota);
            // Chỉ biết bucket sau khi khoá, nên INSERT sau: lock dài hơn, chấp nhận vì nhánh này hiếm.
            var bucket = gaStrategy.reserveAcrossBuckets(gaInventoryId, quantity);
            return bucket.isPresent() ? insert(newHold.apply(bucket.getAsInt())) : null;
        }
        Hold hold = newHold.apply(target.bucketNo());
        if (gaStrategy.lockLate()) {
            insert(hold);
            acquire(quota);
            // Tới đây chưa đụng dòng nóng; trừ kho (lấy lock) là câu cuối trước COMMIT.
            return (commit ? gaStrategy.reserveAndCommit(gaInventoryId, quantity) : reserve(target, gaInventoryId, quantity)) ? hold : null;
        }
        acquire(quota);
        return reserve(target, gaInventoryId, quantity) ? insert(hold) : null;
    }

    /** Đang nằm nhờ trong transaction của người khác (monolith: huỷ đơn, trả vé) thì COMMIT ở đây sẽ chốt luôn việc dở dang của họ. */
    private boolean commitsWithStock(TransactionStatus status) {
        return gaStrategy.commitsWithStock() && status.isNewTransaction();
    }

    private void acquire(Quota quota) {
        if (!quotaCounter.tryAcquire(List.of(quota))) {
            throw new LimitExceeded();
        }
    }

    private Hold insert(Hold hold) {
        repo.insertHold(hold);
        return hold;
    }

    private boolean reserve(Placement target, long gaInventoryId, int quantity) {
        return target.kind() == Placement.Kind.BUCKET
                ? gaStrategy.reserveBucket(gaInventoryId, target.bucketNo(), quantity)
                : gaStrategy.reserve(gaInventoryId, quantity);
    }

    private void countRequest(String outcome) {
        meters.counter("ticketing.hold.requests", "outcome", outcome, "strategy", gaStrategy.kind().name()).increment();
    }

    private void countRetry(String reason) {
        meters.counter("ticketing.hold.tx-retries", "reason", reason, "strategy", gaStrategy.kind().name()).increment();
    }

    @Override
    public Optional<Hold> find(UUID holdId) {
        return repo.findHold(holdId);
    }

    @Override
    public void release(UUID holdId, long userId) {
        get(holdId, userId);
        boolean released = Boolean.TRUE.equals(tx.execute(status -> giveBackIf(repo.releaseByUser(holdId), holdId, status)));
        if (!released && repo.isInCheckout(holdId)) {
            throw Holds.inCheckout();
        }
    }

    @Override
    public void releaseCheckedOut(UUID holdId) {
        tx.executeWithoutResult(status -> giveBackIf(repo.transitionFromActive(holdId, Hold.Status.RELEASED), holdId, status));
    }

    private boolean giveBackIf(boolean released, UUID holdId, TransactionStatus status) {
        if (released) {
            returns.giveBack(List.of(holdId), commitsWithStock(status));
            meters.counter("ticketing.hold.releases", "reason", "user").increment();
        }
        return released;
    }

    @Override
    public Checkout beginCheckout(UUID holdId, long userId, UUID proposedOrderId) {
        Hold hold = get(holdId, userId);
        return new Checkout(hold, repo.beginCheckout(holdId, proposedOrderId, clock.instant()).orElseThrow(Holds::expired));
    }

    @Override
    public boolean convert(UUID holdId) {
        return Boolean.TRUE.equals(tx.execute(status -> repo.convert(holdId)));
    }

    @Override
    public void returnTicket(UUID ticketId, UUID holdId, Long seatId) {
        tx.executeWithoutResult(status -> returns.giveBackSold(ticketId, holdId, seatId, commitsWithStock(status)));
        meters.counter("ticketing.hold.releases", "reason", "returned").increment();
    }

    @Override
    public int expireOverdue(Instant now, Collection<UUID> keep) {
        Integer n = tx.execute(status -> {
            List<UUID> ids = repo.expireBatch(now, keep, false, props.sweeper().batchSize());
            if (!ids.isEmpty()) {
                returns.giveBack(ids, commitsWithStock(status));
            }
            return ids.size();
        });
        if (n != null && n > 0) {
            meters.counter("ticketing.hold.releases", "reason", "expired").increment(n);
        }
        return n == null ? 0 : n;
    }
}
