package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongPredicate;
import java.util.function.Supplier;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.SalePhase;
import com.ticketing.inventory.internal.Holds.HoldResult;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Giữ ghế: được hết hoặc không được ghế nào. Luôn ghi thẳng Postgres, kể cả khi vé đứng chạy v3 (ADR-0012). Sau khi tạo,
 * hold ghế đi chung vòng đời với hold vé đứng qua {@link Holds}.
 */
@Service
class SeatHoldService {

    private static final int MAX_TX_ATTEMPTS = 4;
    /** Best available: số lần thử lại khi ghế vừa chọn bị người khác giữ mất. */
    private static final int MAX_PICKS = 6;
    /** Chọn ngẫu nhiên trong từng này nhóm ghế tốt nhất. Luôn lấy nhóm tốt nhất thì mọi người cùng tranh một chỗ. */
    private static final int CANDIDATES = 16;
    private static final Duration RETRY_SNAPSHOT_AGE = Duration.ofMillis(100);
    private static final Duration REPLAY_WAIT = Duration.ofSeconds(3);

    private static final class LimitExceeded extends RuntimeException {
    }

    /** Ném trong transaction để rollback cả hold lẫn quota. */
    private static final class SeatsTaken extends RuntimeException {
        private final transient List<Long> lost;

        SeatsTaken(List<Long> lost) {
            super(null, null, false, false); // xảy ra hàng nghìn lần khi tranh ghế: không cần stack trace
            this.lost = lost;
        }
    }

    private record Request(UUID holdId, long userId, long performanceId, String idempotencyKey, int quantity, SalePhase phase,
            Instant now) {
    }

    private final InventoryRepository repo;
    private final SeatRepository seats;
    private final AvailabilityService availability;
    private final CampaignApi campaign;
    private final QuotaCounter quotaCounter;
    private final Optional<RedisStock> redis; // chỉ có ở v3
    private final InventoryProperties props;
    private final SeatProperties seatProps;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    SeatHoldService(InventoryRepository repo, SeatRepository seats, AvailabilityService availability, CampaignApi campaign, QuotaCounter quotaCounter,
            Optional<RedisStock> redis, InventoryProperties props, SeatProperties seatProps, TransactionTemplate tx, Clock clock,
            MeterRegistry meters) {
        this.repo = repo;
        this.seats = seats;
        this.availability = availability;
        this.campaign = campaign;
        this.quotaCounter = quotaCounter;
        this.redis = redis;
        this.props = props;
        this.seatProps = seatProps;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    /** Giữ đúng các ghế này. */
    HoldResult hold(long userId, long performanceId, String idempotencyKey, List<Long> seatIds) {
        checkQuantity(seatIds.size());
        if (new HashSet<>(seatIds).size() != seatIds.size()) {
            throw BusinessException.invalid("seatIds contains duplicates");
        }
        var checked = seatProps.precheck() ? seats.precheck(performanceId, seatIds, userId, idempotencyKey)
                : new SeatRepository.Precheck(repo.findHoldIdByIdempotencyKey(userId, idempotencyKey).orElse(null), null);
        if (checked.replay() != null) {
            return new HoldResult(repo.findHold(checked.replay()).orElseThrow(), true);
        }
        Request request = request(userId, performanceId, idempotencyKey, seatIds.size());
        if (seatProps.precheck()) {
            requireAllExist(performanceId, seatIds, checked.statuses());
            var taken = checked.statuses().stream().filter(s -> !s.available()).map(SeatRepository.SeatStatus::seatId).toList();
            if (!taken.isEmpty()) {
                throw unavailable(taken);
            }
        }
        if (seatProps.avoidOrphans()) {
            requireNoOrphans(performanceId, seatIds);
        }
        return withSharedQuota(request, () -> {
            try {
                return create(request, seatIds);
            } catch (SeatsTaken e) {
                requireAllExist(performanceId, e.lost, seats.statuses(performanceId, e.lost));
                throw unavailable(e.lost);
            }
        });
    }

    /** Hệ thống chọn {@code quantity} ghế liền nhau tốt nhất còn trống của khu giá. */
    HoldResult holdBestAvailable(long userId, long performanceId, String idempotencyKey, long priceZoneId, int quantity) {
        checkQuantity(quantity);
        // Ảnh chụp trước, tìm hold cũ sau: nếu chính bản song song của request này lấy mất ghế cuối thì sẽ thấy hold đó.
        var seen = availability.current(performanceId);
        var replay = findReplay(userId, idempotencyKey);
        if (replay.isPresent()) {
            return replay.get();
        }
        SeatPlan plan = availability.plan(performanceId);
        if (!plan.hasZone(priceZoneId)) {
            throw BusinessException.invalid("price zone " + priceZoneId + " has no seats in performance " + performanceId);
        }
        Request request = request(userId, performanceId, idempotencyKey, quantity);
        // Hết ghế thì từ chối trước khi đụng tới quota.
        Availability first = seen.orElseThrow();
        if (plan.adjacent(priceZoneId, quantity, first::isFree, 1, seatProps.avoidOrphans()).isEmpty()) {
            throw noSeats(plan, priceZoneId, quantity, first::isFree);
        }
        return withSharedQuota(request, () -> pickAndCreate(request, plan, priceZoneId, first));
    }

    private HoldResult pickAndCreate(Request request, SeatPlan plan, long priceZoneId, Availability snapshot) {
        Set<Long> lost = new HashSet<>(); // ghế vừa mất có thể chưa hiện trong ảnh chụp
        for (int pick = 1;; pick++) {
            Availability seen = snapshot;
            LongPredicate free = id -> seen.isFree(id) && !lost.contains(id);
            var groups = plan.adjacent(priceZoneId, request.quantity(), free, CANDIDATES, seatProps.avoidOrphans());
            if (groups.isEmpty()) {
                var winner = findReplay(request.userId(), request.idempotencyKey());
                if (winner.isPresent()) {
                    return winner.get();
                }
                throw noSeats(plan, priceZoneId, request.quantity(), free);
            }
            List<Long> chosen = groups.get(ThreadLocalRandom.current().nextInt(groups.size()));
            try {
                return create(request, chosen);
            } catch (SeatsTaken e) {
                countRetry("seat-taken");
                if (pick == MAX_PICKS) {
                    throw unavailable(e.lost);
                }
                lost.addAll(e.lost);
            }
            snapshot = availability.notOlderThan(request.performanceId(), RETRY_SNAPSHOT_AGE).orElseThrow();
        }
    }

    /** Hold → quota → ghế: cùng thứ tự khoá với {@link HoldReturns}, và ghế (dòng bị tranh) khoá sau cùng. */
    private HoldResult create(Request r, List<Long> seatIds) {
        Hold hold = new Hold(r.holdId(), r.performanceId(), r.userId(), r.phase().id(), Hold.Status.ACTIVE, r.idempotencyKey(),
                r.now().plus(props.holdTtl()), r.now(), seatIds.stream().map(id -> new Hold.Item(id, null, 1, null)).toList());
        for (int attempt = 1;; attempt++) {
            try {
                tx.executeWithoutResult(status -> {
                    repo.insertHold(hold);
                    if (!quotaCounter.tryAcquire(List.of(quotaOf(r)))) {
                        throw new LimitExceeded();
                    }
                    Set<Long> got = new HashSet<>(seats.hold(seatProps.strategy(), r.performanceId(), seatIds, hold.id()));
                    if (got.size() < seatIds.size()) {
                        throw new SeatsTaken(seatIds.stream().filter(id -> !got.contains(id)).toList());
                    }
                });
                count("created");
                return new HoldResult(hold, false);
            } catch (PessimisticLockingFailureException e) {
                // Deadlock (hai request giành các ghế chồng nhau): Postgres đã rollback toàn bộ → chạy lại an toàn.
                countRetry("deadlock");
                if (attempt >= MAX_TX_ATTEMPTS) {
                    throw e;
                }
            } catch (DuplicateKeyException e) {
                return findReplay(r.userId(), r.idempotencyKey()).orElseThrow(() -> e);
            } catch (LimitExceeded e) {
                // Bản song song cùng Idempotency-Key có thể vừa chiếm hết quota: đó là replay, không phải vượt giới hạn.
                var winner = findReplay(r.userId(), r.idempotencyKey());
                if (winner.isPresent()) {
                    return winner.get();
                }
                if (redis.isPresent()) {
                    // Redis đã cho qua: DB chưa ghi kịp việc trả vé đứng của user này.
                    throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "quota-not-settled",
                            "Released tickets are still being written, retry shortly");
                }
                throw limitExceeded(r);
            }
        }
    }

    /** v3: chiếm quota ở Redis trước khi ghi DB, vì vé đứng của cùng user chỉ kiểm tra giới hạn ở Redis. */
    private HoldResult withSharedQuota(Request r, Supplier<HoldResult> work) {
        if (redis.isEmpty()) {
            return work.get();
        }
        if (RedisStock.quotaMayBeForgotten(r.phase(), props.holdTtl(), r.now()) && quotaCounter.wouldExceed(r.userId(), r.phase(), r.quantity())) {
            return findReplay(r.userId(), r.idempotencyKey()).orElseThrow(() -> limitExceeded(r));
        }
        RedisStock stock = redis.get();
        var claim = stock.claimSeatQuota(r.userId(), r.idempotencyKey(), r.holdId(), r.quantity(), r.phase(), props.holdTtl());
        if (claim.outcome() == RedisStock.Outcome.REPLAY) {
            return awaitReplay(stock, claim.replayedHoldId());
        }
        if (claim.outcome() == RedisStock.Outcome.LIMIT_EXCEEDED) {
            throw limitExceeded(r);
        }
        boolean kept = false;
        try {
            HoldResult result = work.get();
            kept = !result.replayed();
            return result;
        } finally {
            if (kept) {
                stock.keepClaim(r.userId(), r.idempotencyKey(), props.holdTtl());
            } else {
                stock.dropClaim(quotaOf(r), r.idempotencyKey(), r.holdId());
            }
        }
    }

    /** Request cùng key đang chạy song song: chờ hold của nó hiện ra. */
    private HoldResult awaitReplay(RedisStock stock, UUID holdId) {
        long deadline = System.nanoTime() + REPLAY_WAIT.toNanos();
        do {
            var hold = stock.findHold(holdId).or(() -> repo.findHold(holdId));
            if (hold.isPresent()) {
                return new HoldResult(hold.get(), true);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        } while (System.nanoTime() < deadline);
        throw new BusinessException(HttpStatus.CONFLICT, "request-in-progress",
                "Another request with this Idempotency-Key has not produced a hold, retry shortly");
    }

    private Optional<HoldResult> findReplay(long userId, String idempotencyKey) {
        return repo.findHoldIdByIdempotencyKey(userId, idempotencyKey).flatMap(repo::findHold)
                .map(h -> new HoldResult(h, true));
    }

    private Request request(long userId, long performanceId, String idempotencyKey, int quantity) {
        Instant now = clock.instant();
        return new Request(Ids.uuidV7(), userId, performanceId, idempotencyKey, quantity,
                campaign.openPhase(performanceId, userId, now), now);
    }

    private static Quota quotaOf(Request r) {
        return new Quota(r.userId(), r.phase().id(), r.quantity(), r.phase().perUserLimit());
    }

    private void checkQuantity(int quantity) {
        if (quantity < 1 || quantity > seatProps.maxPerHold()) {
            throw BusinessException.invalid("a hold takes 1 to " + seatProps.maxPerHold() + " seats");
        }
    }

    private static void requireAllExist(long performanceId, List<Long> seatIds, List<SeatRepository.SeatStatus> found) {
        if (found.size() < seatIds.size()) {
            throw BusinessException.invalid("some seatIds do not belong to performance " + performanceId);
        }
    }

    /**
     * Không khoá: hai người mua cùng lúc vẫn có thể cùng để lại một ghế lẻ. Chấp nhận được, vì mất ở đây là một ghế khó bán chứ không phải bán sai, còn khoá cả hàng ghế thì
     * mọi người trong hàng phải chờ nhau.
     */
    private void requireNoOrphans(long performanceId, List<Long> seatIds) {
        SeatPlan plan = availability.plan(performanceId);
        var seen = availability.current(performanceId);
        if (seen.isEmpty() || plan.orphans(seatIds, seen.get()::isFree).isEmpty()) {
            return;
        }
        // Ảnh cũ có thể thiếu ghế vừa bán hay vừa trả: chỉ từ chối theo ảnh mới
        List<Long> orphans = plan.orphans(seatIds, availability.notOlderThan(performanceId, Duration.ZERO).orElseThrow()::isFree);
        if (!orphans.isEmpty()) {
            count("orphan-seat");
            throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "orphan-seat", "This choice leaves single seats nobody can use, move or add a seat",
                    Map.of("seatIds", orphans));
        }
    }

    private BusinessException unavailable(List<Long> lost) {
        count("seat-unavailable");
        return new BusinessException(HttpStatus.CONFLICT, "seat-unavailable", "Some seats were taken by someone else",
                Map.of("seatIds", lost.stream().sorted().toList()));
    }

    private BusinessException noSeats(SeatPlan plan, long priceZoneId, int quantity, LongPredicate free) {
        if (plan.countFree(priceZoneId, free) >= quantity) {
            count("no-adjacent-seats");
            return new BusinessException(HttpStatus.CONFLICT, "no-adjacent-seats", "No " + quantity + " adjacent seats left");
        }
        count("sold-out");
        return new BusinessException(HttpStatus.CONFLICT, "sold-out", "Not enough seats left");
    }

    private BusinessException limitExceeded(Request r) {
        count("limit-exceeded");
        return r.phase().limitExceeded();
    }

    private void count(String outcome) {
        meters.counter("ticketing.hold.requests", "outcome", outcome, "strategy", label()).increment();
    }

    private void countRetry(String reason) {
        meters.counter("ticketing.hold.tx-retries", "reason", reason, "strategy", label()).increment();
    }

    private String label() {
        return "SEAT_" + seatProps.strategy();
    }
}
