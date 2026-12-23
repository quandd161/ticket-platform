package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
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

/** v2c: kho chia bucket — ghi đúng bucket vào hold_item, trả kho về đúng bucket, gom vé lẻ không làm mất vé. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class BucketedGaReservationTests {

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

    private HoldService service(int buckets, Duration ttl) {
        var props = new InventoryProperties(GaStrategy.V2C_BUCKETED, buckets, ttl,
                new InventoryProperties.Sweeper(Duration.ofSeconds(5), 500));
        return new HoldService(repo, campaign, quotaCounter, returns, strategies, props, tx, Clock.systemUTC(), new SimpleMeterRegistry());
    }

    private List<Integer> bucketAvailable(long gaId) {
        return jdbc.sql("SELECT available FROM ga_inventory_bucket WHERE ga_inventory_id = ? ORDER BY bucket_no")
                .param(gaId).query(Integer.class).list();
    }

    @Test
    void stockIsSplitEvenlyAndEveryHoldItemRecordsItsBucket() {
        long perf = 7_001;
        SaleFixtures.openSale(jdbc, perf, 10);
        long gaId = repo.insertGa(perf, 1, 1, 10, 4);
        assertThat(bucketAvailable(gaId)).containsExactly(3, 3, 2, 2);
        assertThat(jdbc.sql("SELECT available FROM ga_inventory WHERE id = ?").param(gaId).query(Integer.class).single())
                .isZero();

        var service = service(4, Duration.ofMinutes(10));
        for (int u = 1; u <= 6; u++) {
            service.holdGa(u, perf, "split-" + u, gaId, 1);
        }

        List<Integer> stamped = jdbc.sql("""
                SELECT hi.bucket_no FROM hold_item hi JOIN hold h ON h.id = hi.hold_id WHERE h.performance_id = ?""")
                .param(perf).query(Integer.class).list();
        assertThat(stamped).hasSize(6).doesNotContainNull();
        assertThat(bucketAvailable(gaId).stream().mapToInt(Integer::intValue).sum()).isEqualTo(4);
        assertThat(repo.gaAvailability(perf).getFirst().available()).isEqualTo(4);
    }

    @Test
    void releaseAndExpiryReturnStockToTheBucketItCameFrom() {
        long perf = 7_002;
        SaleFixtures.openSale(jdbc, perf, 10);
        long gaId = repo.insertGa(perf, 1, 1, 8, 4); // 2,2,2,2

        var released = service(4, Duration.ofMinutes(10)).holdGa(1, perf, "rel-1", gaId, 2).hold();
        int relBucket = bucketOf(released);
        assertThat(bucketAvailable(gaId).get(relBucket)).isZero();
        service(4, Duration.ofMinutes(10)).release(released.id(), 1);
        assertThat(bucketAvailable(gaId)).containsExactly(2, 2, 2, 2);

        var expiring = service(4, Duration.ofSeconds(-1)).holdGa(2, perf, "exp-1", gaId, 2).hold(); // quá hạn ngay
        int expBucket = bucketOf(expiring);
        assertThat(bucketAvailable(gaId).get(expBucket)).isZero();
        service(4, Duration.ofMinutes(10)).expireOverdue(Instant.now(), List.of());
        assertThat(bucketAvailable(gaId)).containsExactly(2, 2, 2, 2);
    }

    private int bucketOf(Hold hold) {
        return jdbc.sql("SELECT bucket_no FROM hold_item WHERE hold_id = ?").param(hold.id())
                .query(Integer.class).single();
    }

    @Test
    void inventoryWithoutBucketsStillWorks() {
        long perf = 7_004;
        SaleFixtures.openSale(jdbc, perf, 10);
        long gaId = repo.insertGa(perf, 1, 1, 3);
        var service = service(8, Duration.ofMinutes(10));
        var hold = service.holdGa(1, perf, "plain-1", gaId, 3).hold();
        assertThat(repo.gaAvailability(perf).getFirst().available()).isZero();
        assertThatThrownBy(() -> service.holdGa(2, perf, "plain-2", gaId, 1)).isInstanceOf(BusinessException.class);
        service.release(hold.id(), 1);
        assertThat(repo.gaAvailability(perf).getFirst().available()).isEqualTo(3);
    }

    /**
     * 10 vé rải ở 8 bucket (2,2,1,1,1,1,1,1), 40 user cùng giữ 2 vé. Không bucket nào đủ 2 vé sau vài hold đầu,
     * nên phần lớn hold phải gom vé. Gom nằm trong transaction tạo hold nên phải bán đúng 5 hold, không sót vé.
     */
    @Test
    void fragmentedStockIsConsolidatedUnderContentionWithoutLosingTickets() throws InterruptedException {
        long perf = 7_003;
        SaleFixtures.openSale(jdbc, perf, 10);
        long gaId = repo.insertGa(perf, 1, 1, 10, 8);
        var service = service(8, Duration.ofMinutes(10));

        AtomicInteger created = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int u = 1; u <= 40; u++) {
                long userId = u;
                executor.submit(() -> {
                    start.await();
                    try {
                        service.holdGa(userId, perf, "frag-" + userId, gaId, 2);
                        created.incrementAndGet();
                    } catch (BusinessException e) {
                        ("sold-out".equals(e.type()) ? soldOut : failed).incrementAndGet();
                    } catch (RuntimeException e) {
                        failed.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
        }

        assertThat(failed.get()).isZero();
        assertThat(created.get()).isEqualTo(5);
        assertThat(soldOut.get()).isEqualTo(35);
        assertThat(bucketAvailable(gaId)).allMatch(a -> a == 0);
        assertThat(jdbc.sql("SELECT count(*) FROM hold WHERE performance_id = ?").param(perf).query(Long.class).single())
                .isEqualTo(5);
    }
}
