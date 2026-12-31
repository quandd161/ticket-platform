package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFixtures;
import com.ticketing.TestcontainersConfiguration;
import com.ticketing.campaign.CampaignApi;
import com.ticketing.inventory.SeatPosition;
import com.ticketing.inventory.internal.Holds.HoldResult;
import com.ticketing.inventory.internal.SeatProperties.Strategy;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Tranh ghế: không ghế nào thuộc hai hold, và hold thua không để lại gì (ghế, dòng hold, quota). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class SeatHoldConcurrencyTests {

    private static final int ROWS = 4;
    private static final int PER_ROW = 10;
    private static final int SEATS = ROWS * PER_ROW;
    private static final int USERS = 300;
    private static final long ZONE = 1;

    @Autowired
    InventoryRepository repo;
    @Autowired
    SeatRepository seats;
    @Autowired
    CampaignApi campaign;
    @Autowired
    QuotaCounter quotaCounter;
    @Autowired
    HoldReturns returns;
    @Autowired
    InventoryProperties props;
    @Autowired
    Holds holds;
    @Autowired
    StockAuditor invariants;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcClient jdbc;

    private SeatHoldService service(Strategy strategy, boolean precheck) {
        var seatProps = new SeatProperties(strategy, precheck, false, 20, Duration.ofMillis(200), Duration.ofSeconds(1), 10);
        var availability = new AvailabilityService(repo, seats, seatProps, Clock.systemUTC());
        return new SeatHoldService(repo, seats, availability, campaign, quotaCounter, Optional.empty(), props, seatProps, tx, Clock.systemUTC(),
                new SimpleMeterRegistry());
    }

    private void createSeats(long perf) {
        SaleFixtures.openSale(jdbc, perf, 4);
        seats.insert(perf, perf, ZONE, LongStream.range(0, SEATS)
                .mapToObj(i -> new SeatPosition(perf * 1_000 + i, (int) (i / PER_ROW) + 1, (int) (i % PER_ROW) + 1)).toList());
    }

    /** @return kết quả theo loại: "created" hoặc mã lỗi nghiệp vụ */
    private static Map<String, Integer> race(int users, BiFunction<Long, Integer, HoldResult> attempt) throws InterruptedException {
        Map<String, Integer> outcomes = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < users; i++) {
                int n = i;
                executor.submit(() -> {
                    start.await();
                    String outcome;
                    try {
                        outcome = attempt.apply(n + 1L, n).replayed() ? "replayed" : "created";
                    } catch (BusinessException e) {
                        outcome = e.type();
                    } catch (RuntimeException e) {
                        outcome = e.toString();
                    }
                    outcomes.merge(outcome, 1, Integer::sum);
                    return null;
                });
            }
            start.countDown();
        }
        return outcomes;
    }

    private void assertConsistent(long perf, int holdRows, int heldSeats) {
        var report = invariants.audit(perf);
        assertThat(report.ok()).as("%s", report).isTrue();
        assertThat(report.seats().held()).isEqualTo(heldSeats);
        assertThat(jdbc.sql("SELECT count(*) FROM hold WHERE performance_id = ?").param(perf).query(Integer.class).single())
                .isEqualTo(holdRows);
    }

    /** Các bộ 3 ghế chồng lên nhau, thứ tự ngẫu nhiên → dễ deadlock nhất. */
    @ParameterizedTest
    @CsvSource({ "SELECT_FOR_UPDATE,false", "CONDITIONAL_UPDATE,false", "CONDITIONAL_UPDATE,true", "SKIP_LOCKED,false" })
    void overlappingChoicesNeverShareASeat(Strategy strategy, boolean precheck) throws Exception {
        long perf = 9_600 + strategy.ordinal() * 2 + (precheck ? 1 : 0);
        createSeats(perf);
        var service = service(strategy, precheck);
        var outcomes = race(USERS, (user, i) -> {
            long a = perf * 1_000 + ThreadLocalRandom.current().nextInt(SEATS - 2);
            List<Long> pick = i % 2 == 0 ? List.of(a, a + 1, a + 2) : List.of(a + 2, a, a + 1);
            return service.hold(user, perf, "race-" + perf + "-" + user, pick);
        });
        assertThat(outcomes).containsOnlyKeys("created", "seat-unavailable");
        assertConsistent(perf, outcomes.get("created"), 3 * outcomes.get("created"));
    }

    @ParameterizedTest
    @CsvSource({ "SELECT_FOR_UPDATE,9701", "CONDITIONAL_UPDATE,9702", "SKIP_LOCKED,9703" })
    void bestAvailableSellsEverySeatOnce(Strategy strategy, long perf) throws Exception {
        createSeats(perf);
        var service = service(strategy, true);
        var outcomes = race(USERS, (user, i) -> service.holdBestAvailable(user, perf, "best-" + perf + "-" + user, ZONE, 2));
        assertThat(outcomes.get("created")).as("%s", outcomes).isEqualTo(SEATS / 2);
        assertThat(outcomes.keySet()).isSubsetOf("created", "sold-out", "seat-unavailable");
        assertConsistent(perf, SEATS / 2, SEATS);
    }

    /** Vừa giữ vừa trả cùng những ghế đó: hai chiều khoá theo cùng thứ tự. */
    @Test
    void holdingAndReleasingTheSameSeats() throws Exception {
        long perf = 9_801;
        createSeats(perf);
        var service = service(Strategy.CONDITIONAL_UPDATE, false);
        var outcomes = race(USERS, (user, i) -> {
            long a = perf * 1_000 + i % 4;
            var result = service.hold(user, perf, "churn-" + user, List.of(a + 1, a));
            holds.release(result.hold().id(), user);
            return result;
        });
        assertThat(outcomes.keySet()).isSubsetOf("created", "seat-unavailable");
        var report = invariants.audit(perf);
        assertThat(report.ok()).as("%s", report).isTrue();
        assertThat(report.seats().available()).isEqualTo(SEATS);
    }

    /** Cùng user, cùng key, song song: một hold, không bị báo nhầm là vượt giới hạn hay mất ghế. */
    @ParameterizedTest
    @CsvSource({ "false,9802", "true,9803" })
    void parallelRetriesOfOneRequestGetTheSameHold(boolean precheck, long perf) throws Exception {
        createSeats(perf);
        var service = service(Strategy.CONDITIONAL_UPDATE, precheck);
        for (int round = 0; round < SEATS; round += 4) { // mỗi vòng chiếm hết giới hạn 4 vé của một user
            long user = 1 + round, first = perf * 1_000 + round;
            var pick = List.of(first, first + 1, first + 2, first + 3);
            var outcomes = race(20, (u, i) -> service.hold(user, perf, "same-" + perf, pick));
            assertThat(outcomes).isEqualTo(Map.of("created", 1, "replayed", 19));
        }
        assertConsistent(perf, SEATS / 4, SEATS);
    }

    /** Chỉ còn đúng số ghế cho một hold: các bản song song không được nhận "hết vé" vì ghế do chính nó giữ. */
    @Test
    void parallelRetriesOfBestAvailableGetTheSameHold() throws Exception {
        for (int round = 0; round < 10; round++) {
            long perf = 9_810 + round;
            SaleFixtures.openSale(jdbc, perf, 4);
            seats.insert(perf, perf, ZONE, List.of(new SeatPosition(perf * 1_000, 1, 1), new SeatPosition(perf * 1_000 + 1, 1, 2)));
            var service = service(Strategy.CONDITIONAL_UPDATE, true);
            var outcomes = race(20, (u, i) -> service.holdBestAvailable(1, perf, "best-" + perf, ZONE, 2));
            assertThat(outcomes).isEqualTo(Map.of("created", 1, "replayed", 19));
        }
    }
}
