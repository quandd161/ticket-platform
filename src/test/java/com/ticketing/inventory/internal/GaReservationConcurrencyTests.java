package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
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

import com.ticketing.TestcontainersConfiguration;
import com.ticketing.inventory.internal.InventoryProperties.GaStrategy;

/** Các chiến lược một dòng (v1–v2b; v2c xem {@link BucketedGaReservationTests}) không bao giờ bán quá kho khi nhiều luồng tranh cùng một dòng. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class GaReservationConcurrencyTests {

    private static final int TICKETS = 50;
    private static final int ATTEMPTS = 300;

    @Autowired
    List<GaReservationStrategy> strategies;
    @Autowired
    InventoryRepository repo;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcClient jdbc;

    @ParameterizedTest
    @EnumSource(value = GaStrategy.class, names = { "V1_SELECT_FOR_UPDATE", "V2_CONDITIONAL_UPDATE", "V2B_LOCK_LATE", "V2B_LOCK_LATE_PRECHECK", "V2B_COMMIT_TOGETHER" })
    void neverOversells(GaStrategy kind) throws InterruptedException {
        GaReservationStrategy strategy = strategies.stream().filter(s -> s.kind() == kind).findFirst().orElseThrow();
        long gaId = repo.insertGa(9_000 + kind.ordinal(), 1, 1, TICKETS);

        AtomicInteger reserved = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < ATTEMPTS; i++) {
                executor.submit(() -> {
                    start.await();
                    Boolean ok = tx.execute(status -> strategy.commitsWithStock() ? strategy.reserveAndCommit(gaId, 1) : strategy.reserve(gaId, 1));
                    (Boolean.TRUE.equals(ok) ? reserved : rejected).incrementAndGet();
                    return null;
                });
            }
            start.countDown(); // thả tất cả cùng lúc để tối đa tranh chấp
        }

        int available = jdbc.sql("SELECT available FROM ga_inventory WHERE id = ?").param(gaId)
                .query(Integer.class).single();
        assertThat(reserved.get()).isEqualTo(TICKETS);
        assertThat(rejected.get()).isEqualTo(ATTEMPTS - TICKETS);
        assertThat(available).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = GaStrategy.class, names = { "V1_SELECT_FOR_UPDATE", "V2_CONDITIONAL_UPDATE", "V2B_LOCK_LATE", "V2B_LOCK_LATE_PRECHECK", "V2B_COMMIT_TOGETHER" })
    void rejectsQuantityLargerThanStock(GaStrategy kind) {
        GaReservationStrategy strategy = strategies.stream().filter(s -> s.kind() == kind).findFirst().orElseThrow();
        long gaId = repo.insertGa(8_500 + kind.ordinal(), 1, 1, 3);
        assertThat(reserve(strategy, gaId, 4)).isFalse();
        assertThat(reserve(strategy, gaId, 3)).isTrue();
        assertThat(reserve(strategy, gaId, 1)).isFalse();
    }

    private boolean reserve(GaReservationStrategy strategy, long gaId, int quantity) {
        return Boolean.TRUE.equals(tx.execute(status -> strategy.commitsWithStock() ? strategy.reserveAndCommit(gaId, quantity)
                : strategy.reserve(gaId, quantity)));
    }
}
