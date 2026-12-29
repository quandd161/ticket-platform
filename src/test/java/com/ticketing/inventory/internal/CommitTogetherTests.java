package com.ticketing.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFixtures;
import com.ticketing.TestcontainersConfiguration;

/** Trừ hay trả kho và COMMIT trong một lượt gửi: app có treo ngay sau đó thì khoá dòng kho cũng đã nhả. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = { "ticketing.inventory.ga-strategy=V2B_COMMIT_TOGETHER", "ticketing.inventory.sweeper.interval=1h" })
class CommitTogetherTests {

    private static final long PERFORMANCE = 7_700;
    private static final long USER = 7_701;

    @Autowired
    Holds holds;
    @Autowired
    HoldReturns returns;
    @Autowired
    InventoryRepository repo;
    @Autowired
    CommitTogetherGaReservation strategy;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcClient jdbc;

    private long performanceId;
    private long ga;

    @BeforeEach
    void setUp() {
        performanceId = PERFORMANCE + jdbc.sql("SELECT count(*) FROM ga_inventory WHERE performance_id BETWEEN ? AND ?")
                .params(PERFORMANCE, PERFORMANCE + 99).query(Long.class).single();
        SaleFixtures.openSale(jdbc, performanceId, 10);
        ga = repo.insertGa(performanceId, 1, 1, 5);
    }

    @Test
    void stockIsCommittedAndUnlockedBeforeTheAppAnswers() {
        tx.executeWithoutResult(status -> {
            assertThat(strategy.reserveAndCommit(ga, 2)).isTrue();
            assertThat(availableToOthers()).isEqualTo(3); // transaction của app vẫn chưa kết thúc
        });
        UUID hold = hold(1);
        tx.executeWithoutResult(status -> {
            assertThat(repo.releaseByUser(hold)).isTrue();
            returns.giveBack(List.of(hold), true);
            assertThat(availableToOthers()).isEqualTo(3);
        });
        assertThat(quota()).isZero();
    }

    @Test
    void notEnoughTicketsUndoesEverythingWrittenBefore() {
        UUID hold = hold(4);
        assertThat(tx.<Boolean>execute(status -> {
            assertThat(repo.transitionFromActive(hold, Hold.Status.EXPIRED)).isTrue();
            boolean reserved = strategy.reserveAndCommit(ga, 2);
            status.setRollbackOnly();
            return reserved;
        })).isFalse();
        assertThat(statusOf(hold)).isEqualTo("ACTIVE");
        assertThat(availableToOthers()).isEqualTo(1);
    }

    /** Ở monolith, huỷ đơn và trả vé gọi vào đây từ transaction của đơn: nó hỏng thì kho cũng phải như cũ. */
    @Test
    void neverCommitsATransactionOpenedBySomeoneElse() {
        UUID released = hold(1);
        UUID sold = hold(2);
        holds.beginCheckout(sold, USER, UUID.randomUUID());
        assertThat(holds.convert(sold)).isTrue();
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            holds.releaseCheckedOut(released);
            holds.returnTicket(UUID.randomUUID(), sold, null);
            hold(1);
            throw new IllegalStateException("order failed");
        })).hasMessage("order failed");
        assertThat(statusOf(released)).isEqualTo("ACTIVE");
        assertThat(availableToOthers()).isEqualTo(2);
        assertThat(quota()).isEqualTo(3);
        assertThat(jdbc.sql("SELECT count(*) FROM hold WHERE performance_id = ?").param(performanceId).query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void everyWayBackReturnsTheTicketsOnce() {
        UUID byUser = hold(1);
        UUID cancelled = hold(1);
        UUID overdue = hold(1);
        UUID sold = hold(2);
        holds.beginCheckout(sold, USER, UUID.randomUUID());
        assertThat(holds.convert(sold)).isTrue();
        assertThat(availableToOthers()).isZero();

        UUID ticket = UUID.randomUUID();
        for (int again = 0; again < 2; again++) {
            holds.release(byUser, USER);
            holds.releaseCheckedOut(cancelled);
            holds.returnTicket(ticket, sold, null);
        }
        jdbc.sql("UPDATE hold SET expires_at = '2000-01-01' WHERE id = ?").param(overdue).update();
        assertThat(holds.expireOverdue(Instant.parse("2000-01-02T00:00:00Z"), List.of())).isEqualTo(1);

        assertThat(availableToOthers()).isEqualTo(4);
        assertThat(quota()).isEqualTo(1);
        assertThat(List.of(statusOf(byUser), statusOf(cancelled), statusOf(overdue), statusOf(sold)))
                .containsExactly("RELEASED", "RELEASED", "EXPIRED", "CONVERTED");
    }

    private UUID hold(int quantity) {
        return holds.holdGa(USER, performanceId, UUID.randomUUID().toString(), ga, quantity).hold().id();
    }

    /** Đọc từ kết nối khác và đòi khoá ngay: còn ai giữ khoá dòng kho thì lỗi. */
    private int availableToOthers() {
        return CompletableFuture.supplyAsync(() -> jdbc.sql("SELECT available FROM ga_inventory WHERE id = ? FOR UPDATE NOWAIT").param(ga)
                .query(Integer.class).single()).join();
    }

    private String statusOf(UUID hold) {
        return jdbc.sql("SELECT status FROM hold WHERE id = ?").param(hold).query(String.class).single();
    }

    private int quota() {
        return jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM user_purchase WHERE user_id = ? AND sale_phase_id IN (SELECT sale_phase_id FROM hold WHERE performance_id = ?)")
                .params(USER, performanceId).query(Integer.class).single();
    }
}
