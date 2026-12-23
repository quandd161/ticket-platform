package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFixtures;
import com.ticketing.TestcontainersConfiguration;
import com.ticketing.campaign.CampaignApi;
import com.ticketing.inventory.internal.InventoryProperties.GaStrategy;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Invariant #2 khi cùng một user gửi nhiều request song song. v0 bỏ qua vì cố ý sai kho. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class QuotaConcurrencyTests {

    private static final int REQUESTS = 40;

    @Autowired
    List<GaReservationStrategy> strategies;
    @Autowired
    InventoryRepository repo;
    @Autowired
    CampaignApi campaign;
    @Autowired
    QuotaCounter quotaCounter;
    @Autowired
    HoldReturns returns;
    @Autowired
    StockAuditor invariants;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcClient jdbc;

    private HoldService service;
    private long perf;
    private long ga;

    private void setUp(GaStrategy kind, long base, int tickets, int limit) {
        var props = new InventoryProperties(kind, 4, Duration.ofMinutes(10),
                new InventoryProperties.Sweeper(Duration.ofSeconds(5), 500));
        service = new HoldService(repo, campaign, quotaCounter, returns, strategies, props, tx, Clock.systemUTC(), new SimpleMeterRegistry());
        perf = base + kind.ordinal();
        SaleFixtures.openSale(jdbc, perf, limit);
        ga = repo.insertGa(perf, 1, 1, tickets, props.bucketsForNewGa());
    }

    /** @return số lần theo kết quả: "ok" hoặc mã lỗi nghiệp vụ; lỗi khác tính theo tên exception. */
    private static Map<String, AtomicInteger> runConcurrently(int n, java.util.function.IntFunction<Callable<?>> task)
            throws InterruptedException {
        Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                Callable<?> call = task.apply(i);
                executor.submit(() -> {
                    start.await();
                    String outcome;
                    try {
                        call.call();
                        outcome = "ok";
                    } catch (BusinessException e) {
                        outcome = e.type();
                    } catch (Exception e) {
                        outcome = e.toString();
                    }
                    outcomes.computeIfAbsent(outcome, k -> new AtomicInteger()).incrementAndGet();
                    return null;
                });
            }
            start.countDown();
        }
        return outcomes;
    }

    @ParameterizedTest
    @EnumSource(value = GaStrategy.class, names = { "V0_NAIVE", "V3_REDIS_KAFKA" }, mode = EnumSource.Mode.EXCLUDE)
    void sameUserCannotExceedLimitWithParallelRequests(GaStrategy kind) throws InterruptedException {
        setUp(kind, 9_100, 1_000, 3);
        var outcomes = runConcurrently(REQUESTS, i -> () -> service.holdGa(1, perf, kind + "-par-" + i, ga, 1));
        assertThat(outcomes.keySet()).isEqualTo(Set.of("ok", "limit-exceeded"));
        assertThat(outcomes.get("ok").get()).isEqualTo(3);
        assertThat(repo.gaAvailability(perf).getFirst().available()).isEqualTo(997);
        assertThat(invariants.audit(perf).ok()).isTrue();
    }

    /** Double-click: bản thua thấy quota đã đầy vì chính bản thắng → phải nhận lại hold đó, không phải 422. */
    @ParameterizedTest
    @EnumSource(value = GaStrategy.class, names = { "V0_NAIVE", "V3_REDIS_KAFKA" }, mode = EnumSource.Mode.EXCLUDE)
    void parallelDuplicatesOfOneRequestAllGetTheSameHold(GaStrategy kind) throws InterruptedException {
        setUp(kind, 9_200, 1_000, 2);
        Set<UUID> ids = ConcurrentHashMap.newKeySet();
        var outcomes = runConcurrently(REQUESTS, i -> () -> ids.add(service.holdGa(1, perf, kind + "-dbl", ga, 2).hold().id()));
        assertThat(outcomes.keySet()).isEqualTo(Set.of("ok"));
        assertThat(ids).hasSize(1);
        assertThat(repo.gaAvailability(perf).getFirst().available()).isEqualTo(998);
        assertThat(invariants.audit(perf).ok()).isTrue();
    }

    /** Vài user giữ rồi huỷ liên tục trên cùng dòng kho: sai thứ tự khoá quota/kho sẽ lộ ra thành deadlock. */
    @ParameterizedTest
    @EnumSource(value = GaStrategy.class, names = { "V0_NAIVE", "V3_REDIS_KAFKA" }, mode = EnumSource.Mode.EXCLUDE)
    void holdAndReleaseByTheSameUsersDoNotDeadlock(GaStrategy kind) throws InterruptedException {
        setUp(kind, 9_300, 1_000, 100);
        var outcomes = runConcurrently(REQUESTS, i -> () -> {
            long user = i % 4;
            for (int round = 0; round < 10; round++) {
                service.release(service.holdGa(user, perf, kind + "-churn-" + i + "-" + round, ga, 1).hold().id(), user);
            }
            return null;
        });
        assertThat(outcomes.keySet()).isEqualTo(Set.of("ok"));
        assertThat(repo.gaAvailability(perf).getFirst().available()).isEqualTo(1_000);
        assertThat(invariants.audit(perf).ok()).isTrue();
    }
}
