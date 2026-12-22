package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;

import com.ticketing.RedisKafkaContainers;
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
    InvariantController invariants;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    KafkaListenerEndpointRegistry listeners;

    @Test
    void sellsExactStockAndLedgerCatchesUp() throws InterruptedException {
        long perf = 6_001;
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
        long ga = repo.insertGa(perf, 1, 1, 5);
        Hold h = holds.holdGa(1, perf, "exp", ga, 3).hold();
        awaitSettled(ga);
        jdbc.sql("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?").param(h.id()).update();
        holds.expireOverdue();
        holds.expireOverdue();
        awaitSettled(ga);
        assertThat(repo.findHold(h.id()).orElseThrow().status()).isEqualTo(Hold.Status.EXPIRED);
        assertConsistent(perf, ga, 5);
    }

    /** Hold tạo từ thời v0–v2 không có trong Redis: sweeper v3 vẫn phải trả vé ngay. */
    @Test
    void overdueHoldUnknownToRedisIsExpiredInDatabase() {
        long perf = 6_007;
        long ga = repo.insertGa(perf, 1, 1, 5);
        Instant past = Instant.now().minusSeconds(2);
        Hold old = new Hold(UUID.randomUUID(), perf, 1, Hold.Status.ACTIVE, "legacy", past, past,
                List.of(new Hold.Item(null, ga, 2, null)));
        repo.insertHold(old);
        repo.adjustStock(ga, -2);
        holds.expireOverdue();
        assertThat(repo.findHold(old.id()).orElseThrow().status()).isEqualTo(Hold.Status.EXPIRED);
        assertThat(repo.stockOf(ga).orElseThrow().available()).isEqualTo(5);
    }

    @Test
    void duplicateDeliveryChangesNothing() {
        long perf = 6_004;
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
        assertThat(invariants.check(perf).ok()).isTrue();
    }

    private long holdRows(long perf) {
        return jdbc.sql("SELECT count(*) FROM hold WHERE performance_id = ?").param(perf).query(Long.class).single();
    }
}
