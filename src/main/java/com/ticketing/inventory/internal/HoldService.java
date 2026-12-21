package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import io.micrometer.core.instrument.MeterRegistry;

@Service
class HoldService {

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

    record HoldResult(Hold hold, boolean replayed) {
    }

    HoldResult holdGa(long userId, long performanceId, String idempotencyKey, long gaInventoryId, int quantity) {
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

        if (gaStrategy.definitelySoldOut(gaInventoryId, quantity)) {
            meters.counter("ticketing.hold.requests", "outcome", "sold-out", "strategy", gaStrategy.kind().name())
                    .increment();
            throw new BusinessException(HttpStatus.CONFLICT, "sold-out", "Not enough tickets left");
        }

        Instant now = clock.instant();
        Hold hold = new Hold(Ids.uuidV7(), performanceId, userId, Hold.Status.ACTIVE, idempotencyKey,
                now.plus(props.holdTtl()), now, List.of(new Hold.Item(null, gaInventoryId, quantity)));
        try {
            tx.executeWithoutResult(status -> {
                if (gaStrategy.lockLate()) {
                    repo.insertHold(hold);   // không đụng dòng nóng
                    reserveOrThrow(gaInventoryId, quantity); // lấy lock ngay trước COMMIT; hết vé → rollback cả hold
                } else {
                    reserveOrThrow(gaInventoryId, quantity);
                    repo.insertHold(hold);
                }
            });
        } catch (BusinessException e) {
            meters.counter("ticketing.hold.requests", "outcome", e.type(), "strategy", gaStrategy.kind().name())
                    .increment();
            throw e;
        } catch (DuplicateKeyException e) {
            // Hai request cùng Idempotency-Key chạy song song: request thua trả về hold của request thắng.
            UUID winner = repo.findHoldIdByIdempotencyKey(userId, idempotencyKey).orElseThrow(() -> e);
            return new HoldResult(repo.findHold(winner).orElseThrow(), true);
        }
        meters.counter("ticketing.hold.requests", "outcome", "created", "strategy", gaStrategy.kind().name()).increment();
        return new HoldResult(hold, false);
    }

    private void reserveOrThrow(long gaInventoryId, int quantity) {
        if (!gaStrategy.reserve(gaInventoryId, quantity)) {
            throw new BusinessException(HttpStatus.CONFLICT, "sold-out", "Not enough tickets left");
        }
    }

    Hold get(UUID holdId, long userId) {
        return repo.findHold(holdId)
                .filter(h -> h.userId() == userId)
                .orElseThrow(() -> BusinessException.notFound("hold", holdId));
    }

    /** Huỷ hold, trả kho. Idempotent: hold không còn ACTIVE → không làm gì. */
    void release(UUID holdId, long userId) {
        get(holdId, userId);
        tx.executeWithoutResult(status -> {
            if (repo.transitionFromActive(holdId, userId, Hold.Status.RELEASED)) {
                repo.returnStock(List.of(holdId));
                meters.counter("ticketing.hold.releases", "reason", "user").increment();
            }
        });
    }

    /** Một lô của sweeper. @return số hold đã hết hạn và được trả kho. */
    int expireOverdue() {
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
