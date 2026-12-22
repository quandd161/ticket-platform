package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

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

    private final InventoryRepository repo;
    private final GaReservationStrategy gaStrategy;
    private final InventoryProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    HoldService(InventoryRepository repo, List<GaReservationStrategy> strategies, InventoryProperties props,
            TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.repo = repo;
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
        UUID holdId = Ids.uuidV7();
        Placement placement = gaStrategy.plan(gaInventoryId, quantity);
        try {
            for (int attempt = 1; placement.kind() != Placement.Kind.SOLD_OUT; attempt++) {
                Placement target = placement;
                Hold hold = null;
                try {
                    hold = tx.execute(status -> {
                        Hold created = createHold(target, gaInventoryId, quantity, bucketNo -> new Hold(holdId,
                                performanceId, userId, Hold.Status.ACTIVE, idempotencyKey, now.plus(props.holdTtl()), now,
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
        } catch (DuplicateKeyException e) {
            // Hai request cùng Idempotency-Key chạy song song: request thua trả về hold của request thắng.
            UUID winner = repo.findHoldIdByIdempotencyKey(userId, idempotencyKey).orElseThrow(() -> e);
            return new HoldResult(repo.findHold(winner).orElseThrow(), true);
        }
        countRequest("sold-out");
        throw new BusinessException(HttpStatus.CONFLICT, "sold-out", "Not enough tickets left");
    }

    /** Chạy trong transaction. @return null nếu không trừ được kho ở {@code target}. */
    private Hold createHold(Placement target, long gaInventoryId, int quantity, Function<Integer, Hold> newHold) {
        if (target.kind() == Placement.Kind.ALL_BUCKETS) {
            // Chỉ biết bucket sau khi khoá, nên INSERT sau: lock dài hơn, chấp nhận vì nhánh này hiếm.
            var bucket = gaStrategy.reserveAcrossBuckets(gaInventoryId, quantity);
            return bucket.isPresent() ? insert(newHold.apply(bucket.getAsInt())) : null;
        }
        Hold hold = newHold.apply(target.bucketNo());
        if (gaStrategy.lockLate()) {
            insert(hold); // không đụng dòng nóng; trừ kho (lấy lock) là câu cuối trước COMMIT
            return reserve(target, gaInventoryId, quantity) ? hold : null;
        }
        return reserve(target, gaInventoryId, quantity) ? insert(hold) : null;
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
    public Hold get(UUID holdId, long userId) {
        return repo.findHold(holdId)
                .filter(h -> h.userId() == userId)
                .orElseThrow(() -> BusinessException.notFound("hold", holdId));
    }

    @Override
    public void release(UUID holdId, long userId) {
        get(holdId, userId);
        tx.executeWithoutResult(status -> {
            if (repo.transitionFromActive(holdId, userId, Hold.Status.RELEASED)) {
                repo.returnStock(List.of(holdId));
                meters.counter("ticketing.hold.releases", "reason", "user").increment();
            }
        });
    }

    @Override
    public int expireOverdue() {
        Integer n = tx.execute(status -> {
            List<UUID> ids = repo.expireBatch(clock.instant(), props.sweeper().batchSize());
            if (!ids.isEmpty()) {
                repo.returnStock(ids);
            }
            return ids.size();
        });
        if (n != null && n > 0) {
            meters.counter("ticketing.hold.releases", "reason", "expired").increment(n);
        }
        return n == null ? 0 : n;
    }
}
