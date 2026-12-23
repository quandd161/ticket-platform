package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;

import com.ticketing.RedisKafkaContainers;
import com.ticketing.SaleFixtures;
import com.ticketing.TestcontainersConfiguration;
import com.ticketing.shared.BusinessException;

/** v3 đi hết đường ống thật: Redis Lua → stream → Kafka → Postgres. */
@Import({ TestcontainersConfiguration.class, RedisKafkaContainers.class })
@SpringBootTest(properties = { "ticketing.inventory.ga-strategy=V3_REDIS_KAFKA",
        "ticketing.inventory.sweeper.interval=1h", "ticketing.inventory.reconcile-interval=1h" })
class RedisHoldServiceTests {

    @Autowired
    Holds holds;
    @Autowired
    RedisStock stock;
    @Autowired
    LedgerWriter ledger;
    @Autowired
    StockReconciler reconciler;
    @Autowired
    InventoryRepository repo;
    @Autowired
    StockAuditor invariants;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    KafkaListenerEndpointRegistry listeners;
    @Autowired
    ConsumerFactory<String, String> consumers;

    @Test
    void sellsExactStockAndLedgerCatchesUp() throws InterruptedException {
        long perf = 6_001;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 50);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int u = 1; u <= 300; u++) {
                long user = u;
                executor.submit(() -> {
                    start.await();
                    try {
                        holds.holdGa(user, perf, "v3-" + user, ga, 1);
                        created.incrementAndGet();
                    } catch (BusinessException e) {
                        soldOut.incrementAndGet();
                    }
                    return null;
                });
            }
            start.countDown();
        }
        assertThat(created.get()).isEqualTo(50);
        assertThat(soldOut.get()).isEqualTo(250);
        awaitSettled(ga);
        assertThat(holdRows(perf)).isEqualTo(50);
        assertConsistent(perf, ga, 0);
    }

    @Test
    void replayReturnsSameHoldAndReleaseIsIdempotentEvenBeforeLedgerWrite() {
        long perf = 6_002;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 5);
        listeners.getListenerContainer("inventory-ledger").pause(); // hold chưa tới DB khi bị huỷ
        UUID id;
        try {
            var first = holds.holdGa(1, perf, "same-key", ga, 2);
            var again = holds.holdGa(1, perf, "same-key", ga, 2);
            id = first.hold().id();
            assertThat(again.replayed()).isTrue();
            assertThat(again.hold()).isEqualTo(first.hold());
            assertThatThrownBy(() -> holds.get(id, 999)).isInstanceOf(BusinessException.class);
            holds.release(id, 1);
            holds.release(id, 1);
            assertThat(stock.level(ga).orElseThrow().available()).isEqualTo(5);
        } finally {
            listeners.getListenerContainer("inventory-ledger").resume();
        }
        awaitSettled(ga);
        assertThat(repo.findHold(id).orElseThrow().status()).isEqualTo(Hold.Status.RELEASED);
        assertConsistent(perf, ga, 5);
    }

    @Test
    void overdueHoldIsExpiredInBothStores() {
        long perf = 6_003;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 5);
        Hold h = holds.holdGa(1, perf, "exp", ga, 3).hold();
        awaitSettled(ga);
        jdbc.sql("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?").param(h.id()).update();
        holds.expireOverdue(Instant.now(), List.of());
        holds.expireOverdue(Instant.now(), List.of());
        awaitSettled(ga);
        assertThat(repo.findHold(h.id()).orElseThrow().status()).isEqualTo(Hold.Status.EXPIRED);
        assertConsistent(perf, ga, 5);
    }

    /** Hold tạo từ thời v0–v2 không có trong Redis: sweeper v3 vẫn phải trả vé ngay. */
    @Test
    void overdueHoldUnknownToRedisIsExpiredInDatabase() {
        long perf = 6_007;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 5);
        Instant past = Instant.now().minusSeconds(2);
        Hold old = new Hold(UUID.randomUUID(), perf, 1, null, Hold.Status.ACTIVE, "legacy", past, past,
                List.of(new Hold.Item(null, ga, 2, null)));
        repo.insertHold(old);
        repo.adjustStock(ga, -2);
        holds.expireOverdue(Instant.now(), List.of());
        assertThat(repo.findHold(old.id()).orElseThrow().status()).isEqualTo(Hold.Status.EXPIRED);
        assertThat(repo.stockOf(ga).orElseThrow().available()).isEqualTo(5);
    }

    @Test
    void duplicateDeliveryChangesNothing() {
        long perf = 6_004;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 5);
        Hold h = holds.holdGa(1, perf, "dup", ga, 2).hold();
        awaitSettled(ga);
        var event = HoldEvent.of(HoldEvent.Type.RESERVED, h);
        ledger.apply(List.of(event, event));
        assertConsistent(perf, ga, 3);
        holds.release(h.id(), 1);
        awaitSettled(ga);
        ledger.apply(List.of(event, HoldEvent.of(HoldEvent.Type.RELEASED, h)));
        assertConsistent(perf, ga, 5);
    }

    /** Trả vé rồi bán lại trong cùng một lô khi kho DB bằng 0: không được coi là thiếu vé. */
    @Test
    void releaseAndResaleInOneBatch() {
        long perf = 6_005;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 1);
        Hold a = holds.holdGa(1, perf, "resale-a", ga, 1).hold();
        awaitSettled(ga);
        listeners.getListenerContainer("inventory-ledger").pause();
        try {
            holds.release(a.id(), 1);
            holds.holdGa(2, perf, "resale-b", ga, 1);
        } finally {
            listeners.getListenerContainer("inventory-ledger").resume();
        }
        awaitSettled(ga);
        assertThat(holdRows(perf)).isEqualTo(2);
        assertConsistent(perf, ga, 0);
    }

    /** Redis cho qua nhiều hơn kho thật (giả lập mất dữ liệu): DB không bán quá, đối soát kéo Redis về. */
    @Test
    void databaseIsFinalGateAndReconcilerRepairsRedis() {
        long perf = 6_006;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 2);
        holds.holdGa(1, perf, "gate-1", ga, 1);
        awaitSettled(ga);
        redis.opsForHash().put("ga:" + ga, "available", "4"); // đúng phải là 1
        for (int u = 2; u <= 4; u++) {
            holds.holdGa(u, perf, "gate-" + u, ga, 1);
        }
        awaitSettled(ga);
        assertThat(holdRows(perf)).isEqualTo(2);
        assertThat(repo.stockOf(ga).orElseThrow().available()).isZero();
        assertThat(stock.level(ga).orElseThrow().available()).isEqualTo(1); // còn lệch

        reconciler.reconcile();
        assertThat(stock.level(ga).orElseThrow().available()).isEqualTo(1); // lần đầu chỉ ghi nhận
        reconciler.reconcile();
        assertConsistent(perf, ga, 0);
    }

    /** Redis failover mất lần giảm bộ đếm event và một lần trừ kho: đối soát vẫn phải tự chạy được. */
    @Test
    void reconcilerRecoversFromACounterThatNeverReachesZero() throws InterruptedException {
        long perf = 6_020;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 10);
        holds.holdGa(1, perf, "stuck-1", ga, 1);
        awaitSettled(ga);
        redis.opsForHash().put("ga:" + ga, "unsettled", "7");
        redis.opsForHash().put("ga:" + ga, "available", "10"); // đúng phải là 9

        // Event thật đang bay thì không được đặt lại bộ đếm
        var listener = listeners.getListenerContainer("inventory-ledger");
        listener.pause();
        try {
            while (!listener.isContainerPaused()) {
                Thread.sleep(20);
            }
            holds.holdGa(2, perf, "stuck-2", ga, 1);
            reconciler.reconcile();
            Thread.sleep(500);
            assertThat(stock.level(ga).orElseThrow().unsettled()).isEqualTo(8);
            holds.holdGa(3, perf, "stuck-3", ga, 1); // đi sau mốc: mốc này không còn giá trị
        } finally {
            listener.resume();
        }
        Instant deadline = Instant.now().plusSeconds(20);
        while (repo.stockOf(ga).orElseThrow().available() != 7) {
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(20);
        }
        Thread.sleep(300);
        assertThat(stock.level(ga).orElseThrow().unsettled()).isEqualTo(7);

        reconciler.reconcile();
        awaitSettled(ga);
        reconciler.reconcile();
        reconciler.reconcile();
        assertConsistent(perf, ga, 7);
    }

    @Test
    void userLimitIsEnforcedInRedisAndGivenBackOnRelease() throws InterruptedException {
        long perf = 6_008;
        SaleFixtures.openSale(jdbc, perf, 3);
        long ga = repo.insertGa(perf, 1, 1, 100);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger limited = new AtomicInteger();
        var ids = new ConcurrentLinkedQueue<UUID>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) {
                String key = "limit-" + i;
                executor.submit(() -> {
                    try {
                        ids.add(holds.holdGa(1, perf, key, ga, 1).hold().id());
                        created.incrementAndGet();
                    } catch (BusinessException e) {
                        assertThat(e.type()).isEqualTo("limit-exceeded");
                        limited.incrementAndGet();
                    }
                });
            }
        }
        assertThat(created.get()).isEqualTo(3);
        assertThat(limited.get()).isEqualTo(37);
        UUID first = ids.peek();
        holds.release(first, 1);
        holds.release(first, 1);
        holds.holdGa(1, perf, "limit-again", ga, 1);
        assertThatThrownBy(() -> holds.holdGa(1, perf, "limit-over", ga, 1)).isInstanceOf(BusinessException.class);
        awaitSettled(ga);
        assertConsistent(perf, ga, 97);
    }

    /**
     * User đổi khu liên tục khi đã chạm giới hạn. Event của hai kho phải đến DB đúng thứ tự, nếu không DB thấy user
     * vượt giới hạn tạm thời và từ chối một hold hợp lệ.
     */
    @Test
    void switchingSectionsAtTheLimitIsNeverRejectedByTheLedger() {
        long perf = 6_009;
        long phase = SaleFixtures.openSale(jdbc, perf, 2);
        long[] gas = new long[6];
        for (int i = 0; i < gas.length; i++) {
            gas[i] = repo.insertGa(perf, i + 1, 1, 10);
        }
        UUID last = null;
        for (int round = 0; round < 60; round++) {
            if (last != null) {
                holds.release(last, 1);
            }
            last = holds.holdGa(1, perf, "switch-" + round, gas[round % gas.length], 2).hold().id();
        }
        for (long ga : gas) {
            awaitSettled(ga);
        }
        assertThat(repo.findHold(last).orElseThrow().status()).isEqualTo(Hold.Status.ACTIVE);
        assertThat(holds.get(last, 1).status()).isEqualTo(Hold.Status.ACTIVE);
        assertThat(holdRows(perf)).isEqualTo(60);
        assertThat(redis.opsForValue().get(RedisStock.quotaKey(phase, 1))).isEqualTo("2");
        assertThat(invariants.audit(perf).ok()).isTrue();
        // Một consumer đọc cả 3 partition nên sai thứ tự hiếm khi lộ ra ở trên; kiểm tra thẳng điều kiện đảm bảo nó.
        assertThat(partitionsOf(perf)).hasSize(1);
    }

    private Set<Integer> partitionsOf(long perf) {
        Set<Integer> partitions = new HashSet<>();
        int seen = 0;
        try (var consumer = consumers.createConsumer("test-partitions", null)) {
            var all = consumer.partitionsFor(LedgerWriter.TOPIC).stream()
                    .map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            consumer.assign(all);
            consumer.seekToBeginning(all);
            Instant deadline = Instant.now().plusSeconds(20);
            while (seen < 119 && Instant.now().isBefore(deadline)) { // 60 lần giữ + 59 lần huỷ
                for (var record : consumer.poll(Duration.ofMillis(200))) {
                    if (record.value().contains("\"performanceId\":" + perf + ",")) {
                        partitions.add(record.partition());
                        seen++;
                    }
                }
            }
        }
        assertThat(seen).isEqualTo(119);
        return partitions;
    }

    /** Redis mất bộ đếm quota: DB từ chối hold vượt giới hạn, vé quay lại Redis. */
    @Test
    void databaseIsFinalGateForUserLimit() {
        long perf = 6_010;
        long phase = SaleFixtures.openSale(jdbc, perf, 2);
        long ga = repo.insertGa(perf, 1, 1, 10);
        holds.holdGa(1, perf, "q-1", ga, 2);
        awaitSettled(ga);
        redis.delete(RedisStock.quotaKey(phase, 1));
        Hold extra = holds.holdGa(1, perf, "q-2", ga, 2).hold();
        Hold other = holds.holdGa(2, perf, "q-3", ga, 1).hold(); // cùng lô: không bị vạ lây
        awaitSettled(ga);
        assertThat(holds.get(extra.id(), 1).status()).isEqualTo(Hold.Status.RELEASED);
        assertThat(repo.findHold(other.id())).isPresent();
        assertThat(holdRows(perf)).isEqualTo(2);
        assertConsistent(perf, ga, 7);
        assertThatThrownBy(() -> holds.holdGa(1, perf, "q-4", ga, 1)).isInstanceOf(BusinessException.class);
    }

    @Test
    void replayStillWorksAfterTheSaleCloses() throws InterruptedException {
        long perf = 6_011;
        long phase = SaleFixtures.openSale(jdbc, perf, 2);
        jdbc.sql("UPDATE sale_phase SET ends_at = now() + interval '3 seconds' WHERE id = ?").param(phase).update();
        long ga = repo.insertGa(perf, 1, 1, 10);
        Hold h = holds.holdGa(1, perf, "late", ga, 1).hold();
        Thread.sleep(3_100);
        var again = holds.holdGa(1, perf, "late", ga, 1);
        assertThat(again.replayed()).isTrue();
        assertThat(again.hold().id()).isEqualTo(h.id());
        assertThatThrownBy(() -> holds.holdGa(1, perf, "late-new", ga, 1))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.type()).isEqualTo("sale-not-open"));
    }

    private void awaitSettled(long ga) {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (stock.level(ga).orElseThrow().unsettled() != 0) {
            assertThat(Instant.now()).as("ledger did not catch up").isBefore(deadline);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private void assertConsistent(long perf, long ga, int available) {
        assertThat(stock.level(ga).orElseThrow().available()).isEqualTo(available);
        assertThat(repo.stockOf(ga).orElseThrow().available()).isEqualTo(available);
        assertThat(invariants.audit(perf).ok()).isTrue();
    }

    private long holdRows(long perf) {
        return jdbc.sql("SELECT count(*) FROM hold WHERE performance_id = ?").param(perf).query(Long.class).single();
    }
}
