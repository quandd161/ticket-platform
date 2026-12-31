package com.ticketing.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.ticketing.payment.internal.GatewayBreaker.Permit;

class GatewayBreakerTests {

    private long now = Long.MAX_VALUE - 10; // nanoTime được phép tràn số
    private final GatewayBreaker breaker = new GatewayBreaker(Duration.ofSeconds(5), () -> now);

    private void call(boolean ok) {
        Permit permit = breaker.tryAcquire();
        assertThat(permit).isEqualTo(Permit.NORMAL);
        breaker.done(permit, ok);
    }

    private void breakIt() {
        for (int i = 0; i < GatewayBreaker.FAILURES_TO_OPEN; i++) {
            call(false);
        }
        assertThat(breaker.isOpen()).isTrue();
    }

    @Test
    void aShakyGatewayIsStillCalled() {
        for (int i = 0; i < 1000; i++) {
            call(i % 2 == 0);
        }
        assertThat(breaker.isOpen()).isFalse();
    }

    @Test
    void onlyRecentCallsCount() {
        for (int i = 0; i < GatewayBreaker.FAILURES_TO_OPEN - 1; i++) {
            call(false);
        }
        for (int i = 0; i < GatewayBreaker.WINDOW; i++) {
            call(true);
        }
        for (int i = 0; i < GatewayBreaker.FAILURES_TO_OPEN - 1; i++) {
            call(false);
        }
        assertThat(breaker.isOpen()).isFalse();
    }

    @Test
    void aDeadGatewayIsLeftAloneAndThenTriedByOneCallAtATime() {
        breakIt();
        assertThat(breaker.tryAcquire()).isEqualTo(Permit.REFUSED);
        now += Duration.ofSeconds(5).toNanos();
        assertThat(breaker.tryAcquire()).isEqualTo(Permit.PROBE);
        assertThat(breaker.tryAcquire()).as("một lời gọi thử là đủ").isEqualTo(Permit.REFUSED);

        breaker.done(Permit.PROBE, false);
        assertThat(breaker.tryAcquire()).isEqualTo(Permit.REFUSED);
        now += Duration.ofSeconds(5).toNanos();
        assertThat(breaker.tryAcquire()).isEqualTo(Permit.PROBE);
        breaker.done(Permit.PROBE, true);
        assertThat(breaker.isOpen()).isFalse();
        call(false); // lịch sử cũ đã bỏ: một lỗi không ngắt lại ngay
        assertThat(breaker.isOpen()).isFalse();
    }

    @Test
    void lateAnswersDoNotReopenOrCloseIt() {
        Permit slow = breaker.tryAcquire();
        breakIt();
        breaker.done(slow, true);
        assertThat(breaker.isOpen()).isTrue();
    }
}
