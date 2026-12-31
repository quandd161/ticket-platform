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
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;

import com.ticketing.RedisKafkaContainers;
import com.ticketing.SaleFixtures;
import com.ticketing.TestcontainersConfiguration;
import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.SalePhase;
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
    EventRelay relay;
    @Autowired
    LedgerWriter ledger;
    @Autowired
    StockReconciler reconciler;
    @Autowired
    InventoryRepository repo;
    @Autowired
    CampaignApi campaign;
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

    /** Đợt được kéo dài: bộ đếm của người mua sớm hết hạn theo giờ đóng cũ, trong lúc đợt còn mở. Giới hạn vẫn phải đúng ngay ở câu trả lời. */
    @Test
    void theLimitSurvivesAnExtendedPhase() throws InterruptedException {
        long perf = 6_025;
        long phase = SaleFixtures.openSale(jdbc, perf, 2);
        long ga = repo.insertGa(perf, 1, 1, 10);
        Hold first = holds.holdGa(1, perf, "ext-1", ga, 2).hold();
        holds.holdGa(2, perf, "ext-2", ga, 1);
        awaitSettled(ga);
        redis.delete(List.of(RedisStock.quotaKey(phase, 1), RedisStock.quotaKey(phase, 2)));
        jdbc.sql("UPDATE sale_phase SET starts_at = now() - interval '3 hours', earliest_end = now() - interval '2 hours' WHERE id = ?").param(phase).update();
        Instant deadline = Instant.now().plusSeconds(15);
        while (campaign.openPhase(perf, 1, Instant.now()).earliestEnd() == null) { // lịch bán được nhớ 5 giây
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(100);
        }

        assertLimited(() -> holds.holdGa(1, perf, "ext-3", ga, 1));
        assertLimited(() -> holds.holdGa(2, perf, "ext-4", ga, 2));
        var again = holds.holdGa(1, perf, "ext-1", ga, 2);
        assertThat(again.replayed()).isTrue();
        assertThat(again.hold().id()).isEqualTo(first.id());
        holds.holdGa(2, perf, "ext-5", ga, 1); // còn chỗ thì vẫn mua tiếp được
        holds.holdGa(3, perf, "ext-6", ga, 2);
        awaitSettled(ga);
        assertLimited(() -> holds.holdGa(2, perf, "ext-7", ga, 1)); // bộ đếm mới trong Redis chỉ biết phần sau
        holds.release(first.id(), 1);
        awaitSettled(ga);
        holds.holdGa(1, perf, "ext-8", ga, 2);
        awaitSettled(ga);
        assertConsistent(perf, ga, 4);
    }

    /** Lúc giờ đóng cũ chưa qua đủ lâu thì bộ đếm chắc chắn còn, nên không hỏi Postgres. */
    @Test
    void postgresIsAskedOnlyOnceTheOldCountersMayBeGone() {
        Instant now = Instant.now();
        Duration ttl = Duration.ofMinutes(10);
        var phase = new SalePhase(1, SalePhase.Kind.GENERAL, now.minusSeconds(90_000), now.plusSeconds(90_000), 2);
        assertThat(RedisStock.quotaMayBeForgotten(phase, ttl, now)).isFalse();
        for (int minutes : new int[] { 0, 69, 70 }) {
            var extended = new SalePhase(1, SalePhase.Kind.GENERAL, phase.startsAt(), phase.endsAt(), 2, now.minus(Duration.ofMinutes(minutes)));
            assertThat(RedisStock.quotaMayBeForgotten(extended, ttl, now)).as("%s", minutes).isEqualTo(minutes == 70);
        }
    }

    private static void assertLimited(org.assertj.core.api.ThrowableAssert.ThrowingCallable hold) {
        assertThatThrownBy(hold).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.type()).isEqualTo("limit-exceeded"));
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

    /**
     * Redis đầy (ADR-0027): không nhận hold mới, nhưng mọi việc dở dang phải đi tới cùng. Nếu trả vé hay chuyển event cũng bị từ chối thì
     * chẳng còn gì giải phóng bộ nhớ, và khách đã trả tiền không nhận được vé.
     */
    @Test
    void fullRedisRefusesNewHoldsButFinishesTheOldOnes() {
        long perf = 6_021;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 10);
        Hold released = holds.holdGa(1, perf, "full-1", ga, 1).hold();
        Hold sold = holds.holdGa(2, perf, "full-2", ga, 1).hold();
        Hold returned = holds.holdGa(3, perf, "full-3", ga, 1).hold();
        Hold overdue = holds.holdGa(4, perf, "full-4", ga, 1).hold();
        awaitSettled(ga);
        fill(true);
        try {
            redis.delete("ga:relay-lock"); // relay phải lấy lại được khoá khi Redis đã đầy
            assertThatThrownBy(() -> holds.holdGa(5, perf, "full-5", ga, 1)).rootCause().hasMessageStartingWith("OOM");
            assertThat(stock.level(ga).orElseThrow().available()).as("từ chối thì không được trừ kho").isEqualTo(6);
            assertThat(holds.holdGa(1, perf, "full-1", ga, 1).replayed()).isTrue();

            holds.release(released.id(), 1);
            for (Hold h : List.of(sold, returned)) {
                holds.beginCheckout(h.id(), h.userId(), UUID.randomUUID());
                assertThat(holds.convert(h.id())).isTrue();
            }
            awaitSettled(ga);
            holds.returnTicket(UUID.randomUUID(), returned.id(), null);
            jdbc.sql("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?").param(overdue.id()).update();
            holds.expireOverdue(Instant.now(), List.of());
            awaitSettled(ga);
            assertConsistent(perf, ga, 9);
        } finally {
            fill(false);
        }
        holds.holdGa(5, perf, "full-5", ga, 1); // khách gửi lại đúng request đó
        awaitSettled(ga);
        assertConsistent(perf, ga, 8);
    }

    /** Nhiều instance: instance đang chuyển event mà dừng thì instance khác phải làm tiếp ngay, không chờ khoá hết hạn. */
    @Test
    void stoppedRelayHandsOverAtOnceButNeverTakesAwaySomeoneElsesLock() {
        long perf = 6_029;
        SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 10);
        holds.holdGa(1, perf, "relay-1", ga, 1);
        awaitSettled(ga); // relay này đang giữ khoá
        relay.stop();
        try {
            assertThat(redis.hasKey("ga:relay-lock")).isFalse();
            redis.opsForValue().set("ga:relay-lock", "other");
            relay.start();
            relay.stop();
            assertThat(redis.opsForValue().get("ga:relay-lock")).isEqualTo("other");
        } finally {
            redis.delete("ga:relay-lock");
            relay.start();
        }
        holds.holdGa(2, perf, "relay-2", ga, 1);
        awaitSettled(ga);
        assertConsistent(perf, ga, 8);
    }

    /** DB vẫn phải từ chối được hold thừa, và đối soát vẫn sửa được kho, khi Redis đầy. */
    @Test
    void ledgerAndReconcilerStillWorkWhenRedisIsFull() {
        long perf = 6_022;
        long phase = SaleFixtures.openSale(jdbc, perf, 2);
        long stuck = repo.insertGa(perf, 2, 1, 10);
        long ga = repo.insertGa(perf, 1, 1, 10);
        holds.holdGa(2, perf, "fix-0", stuck, 1);
        awaitSettled(stuck);
        holds.holdGa(1, perf, "fix-1", ga, 2);
        awaitSettled(ga);
        redis.delete(RedisStock.quotaKey(phase, 1));
        var listener = listeners.getListenerContainer("inventory-ledger");
        listener.pause();
        Hold extra;
        try {
            extra = holds.holdGa(1, perf, "fix-2", ga, 2).hold();
            fill(true);
        } finally {
            listener.resume();
        }
        try {
            awaitSettled(ga);
            assertThat(holds.get(extra.id(), 1).status()).isEqualTo(Hold.Status.RELEASED);
            assertConsistent(perf, ga, 8);
            stock.giveBackQuota(Quota.toGiveBack(1, phase, 1)); // như lúc trả ghế
        } finally {
            fill(false);
        }
        redis.opsForHash().put("ga:" + ga, "available", "3");
        redis.opsForHash().put("ga:" + stuck, "unsettled", "1"); // được duyệt trước; mốc của nó bị từ chối thì kho sau vẫn phải được sửa
        fill(true);
        try {
            reconciler.reconcile();
            reconciler.reconcile();
            assertThat(stock.level(ga).orElseThrow().available()).isEqualTo(8);
            // Mốc đã nằm trong Kafka từ trước khi đầy: xử lý không được thì cả lô bị gửi lại mãi
            ledger.apply(List.of(HoldEvent.checkpoint(stuck, perf, stock.level(stuck).orElseThrow().version())));
            assertThat(stock.level(stuck).orElseThrow().unsettled()).isZero();
        } finally {
            fill(false);
        }
        assertConsistent(perf, ga, 8);
    }

    /**
     * Hold đã xong và đã nằm trong Postgres thì sớm rời Redis (ADR-0027), nếu không Redis đầy vì hold thì hàng giờ sau mới bán lại được.
     * Vắng nó rồi thì mọi câu trả lời phải y như cũ.
     */
    @Test
    void finishedHoldsLeaveRedisSoonAndNothingChangesForTheUser() {
        long perf = 6_023;
        long phase = SaleFixtures.openSale(jdbc, perf, 10);
        long ga = repo.insertGa(perf, 1, 1, 10);
        Hold released = holds.holdGa(1, perf, "gone-1", ga, 1).hold();
        Hold sold = holds.holdGa(2, perf, "gone-2", ga, 1).hold();
        Hold overdue = holds.holdGa(3, perf, "gone-3", ga, 1).hold();
        Hold active = holds.holdGa(4, perf, "gone-4", ga, 1).hold();
        holds.release(released.id(), 1);
        awaitSettled(ga);
        holds.beginCheckout(sold.id(), 2, UUID.randomUUID());
        assertThat(holds.convert(sold.id())).isTrue();
        jdbc.sql("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?").param(overdue.id()).update();
        holds.expireOverdue(Instant.now(), List.of());
        awaitSettled(ga);

        for (Hold h : List.of(released, sold, overdue)) {
            assertThat(redis.getExpire("hold:" + h.id())).as("%s; -1: không có hạn, -2: đã đi rồi", h.idempotencyKey()).isLessThanOrEqualTo(10).isNotEqualTo(-1);
            redis.delete("hold:" + h.id()); // như lúc hết TTL
        }
        assertThat(redis.getExpire("hold:" + active.id())).isGreaterThan(3_600);
        assertThat(redis.hasKey(RedisStock.quotaKey(phase, 1))).as("đếm về 0 thì không cần key").isFalse();
        assertThat(redis.hasKey(RedisStock.quotaKey(phase, 2))).isTrue();

        assertThat(holds.get(released.id(), 1).status()).isEqualTo(Hold.Status.RELEASED);
        for (var again : List.of(holds.holdGa(1, perf, "gone-1", ga, 1), holds.holdGa(2, perf, "gone-2", ga, 1))) {
            assertThat(again.replayed()).as("gửi lặp không được giữ thêm vé").isTrue();
        }
        holds.release(released.id(), 1);
        assertThatThrownBy(() -> holds.beginCheckout(released.id(), 1, UUID.randomUUID())).isInstanceOf(BusinessException.class);
        holds.releaseCheckedOut(sold.id());
        assertThat(holds.convert(sold.id())).isTrue();
        assertThat(holds.isSold(sold.id())).isTrue();
        // Kafka gửi lại cả lô sau khi hold đã rời Redis
        ledger.apply(List.of(HoldEvent.of(HoldEvent.Type.RESERVED, released), HoldEvent.of(HoldEvent.Type.RELEASED, released),
                HoldEvent.of(HoldEvent.Type.CONVERTED, sold), HoldEvent.of(HoldEvent.Type.EXPIRED, overdue)));
        holds.expireOverdue(Instant.now(), List.of());
        assertThat(redis.hasKey("hold:" + released.id())).as("không được sống lại").isFalse();
        awaitSettled(ga);
        assertConsistent(perf, ga, 8);

        holds.returnTicket(UUID.randomUUID(), sold.id(), null);
        awaitSettled(ga);
        assertConsistent(perf, ga, 9);
    }

    /** Hold bị sổ từ chối không có dòng nào trong Postgres: Redis là nơi duy nhất còn biết nó, nên phải giữ. */
    @Test
    void rejectedHoldStaysInRedis() {
        long perf = 6_024;
        long phase = SaleFixtures.openSale(jdbc, perf, 2);
        long ga = repo.insertGa(perf, 1, 1, 10);
        holds.holdGa(1, perf, "rej-1", ga, 2);
        awaitSettled(ga);
        redis.delete(RedisStock.quotaKey(phase, 1));
        Hold extra = holds.holdGa(1, perf, "rej-2", ga, 2).hold();
        awaitSettled(ga);
        assertThat(repo.findHold(extra.id())).isEmpty();
        assertThat(holds.get(extra.id(), 1).status()).isEqualTo(Hold.Status.RELEASED);
        assertThat(redis.getExpire("hold:" + extra.id())).isGreaterThan(3_600);
    }

    /** maxmemory nhỏ hơn mọi thứ đang có: từ đây Redis coi như đầy. */
    private void fill(boolean full) {
        redis.execute((RedisCallback<Void>) c -> {
            c.serverCommands().setConfig("maxmemory", full ? "1" : "0");
            return null;
        });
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
