package com.ticketing.campaign.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.SaleFixtures;
import com.ticketing.TestcontainersConfiguration;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "ticketing.campaign.lottery-interval=1h")
class LotteryRaceTests {

    @Autowired
    SaleAccessRepository repo;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    JdbcClient jdbc;

    /** Đăng ký gửi trước hạn nhưng tới DB đúng lúc đang bốc thăm: không được báo "thành công" mà lại không có trong danh sách bốc. */
    @Test
    void registrationArrivingDuringTheDrawIsRefused() throws Exception {
        long perf = 9_901;
        SaleFixtures.openSale(jdbc, perf, 4);
        long phase = jdbc.sql("""
                INSERT INTO sale_phase (performance_id, kind, starts_at, ends_at, per_user_limit, registration_ends_at, winner_count,
                                        lottery_seed)
                VALUES (?, 'VERIFIED_FAN', now() + interval '2 days', now() + interval '3 days', 4, now() + interval '1 second', 10, ?)
                RETURNING id""").params(perf, new byte[32]).query(Long.class).single();
        Instant beforeEnd = Instant.now().minusSeconds(5);
        assertThat(repo.register(phase, 1, "d1", beforeEnd)).isTrue();

        CompletableFuture<Boolean> late = tx.execute(s -> {
            assertThat(repo.lockPhaseToDraw(Instant.now().plusSeconds(5))).contains(phase);
            var registering = CompletableFuture.supplyAsync(() -> repo.register(phase, 2, "d2", beforeEnd));
            waitUntilBlocked();
            repo.draw(phase, 3);
            repo.markDrawn(phase, Instant.now());
            return registering;
        });
        assertThat(late.get(5, TimeUnit.SECONDS)).isFalse();
        assertThat(repo.isRegistered(phase, 2)).isFalse();
        assertThat(jdbc.sql("SELECT user_id FROM sale_phase_access WHERE sale_phase_id = ?").param(phase).query(Long.class).list())
                .containsExactly(1L);
    }

    private void waitUntilBlocked() {
        for (int i = 0; i < 100; i++) {
            if (jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'").query(Long.class).single() > 0) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("registration was not blocked by the draw");
    }
}
