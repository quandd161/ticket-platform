package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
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

import com.ticketing.SaleFixtures;
import com.ticketing.TestcontainersConfiguration;
import com.ticketing.campaign.CampaignApi;
import com.ticketing.inventory.internal.InventoryProperties.GaStrategy;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Toàn bộ luồng tạo hold (không chỉ câu trừ kho) dưới tranh chấp: đúng số vé, và với v2b (INSERT trước,
 * trừ kho sau) các hold của request hết vé phải bị rollback, không để lại dòng rác.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class HoldServiceConcurrencyTests {

    private static final int TICKETS = 50;
    private static final int USERS = 300;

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
    TransactionTemplate tx;
    @Autowired
    JdbcClient jdbc;

    @ParameterizedTest
    @EnumSource(value = GaStrategy.class, names = { "V2_CONDITIONAL_UPDATE", "V2B_LOCK_LATE", "V2B_LOCK_LATE_PRECHECK", "V2B_COMMIT_TOGETHER", "V2C_BUCKETED" })
    void exactlyStockManyHoldsAndNoLeftoverRows(GaStrategy kind) throws InterruptedException {
        var props = new InventoryProperties(kind, 8, Duration.ofMinutes(10), new InventoryProperties.Sweeper(Duration.ofSeconds(5), 500));
        var service = new HoldService(repo, campaign, quotaCounter, returns, strategies, props, tx, Clock.systemUTC(), new SimpleMeterRegistry());
        long performanceId = 8_000 + kind.ordinal();
        SaleFixtures.openSale(jdbc, performanceId, 10);
        long gaId = repo.insertGa(performanceId, 1, 1, TICKETS, props.bucketsForNewGa());

        AtomicInteger created = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int u = 1; u <= USERS; u++) {
                long userId = u;
                executor.submit(() -> {
                    start.await();
                    try {
                        service.holdGa(userId, performanceId, kind + "-" + userId, gaId, 1); // key riêng mỗi lượt, tránh replay
                        created.incrementAndGet();
                    } catch (BusinessException e) {
                        if ("sold-out".equals(e.type())) {
                            soldOut.incrementAndGet();
                        }
                    }
                    return null;
                });
            }
            start.countDown();
        }

        long holdRows = jdbc.sql("SELECT count(*) FROM hold WHERE performance_id = ?").param(performanceId)
                .query(Long.class).single();
        int available = repo.gaAvailability(performanceId).getFirst().available();
        assertThat(created.get()).isEqualTo(TICKETS);
        assertThat(soldOut.get()).isEqualTo(USERS - TICKETS);
        assertThat(holdRows).isEqualTo(TICKETS);
        assertThat(available).isZero();
    }
}
