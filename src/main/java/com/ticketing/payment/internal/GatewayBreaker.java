package com.ticketing.payment.internal;

import java.time.Duration;
import java.util.Arrays;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Ngắt mạch: cổng thanh toán chết hẳn thì thôi gọi, thay vì bắt từng khách chờ hết timeout (ADR-0011). Mở khi phần lớn lời gọi gần đây hỏng; sau một lúc
 * cho đúng một lời gọi đi thử, được thì đóng lại. Mỗi instance tự quyết theo những gì nó thấy.
 */
class GatewayBreaker {

    private static final Logger log = LoggerFactory.getLogger(GatewayBreaker.class);
    /** Cổng chập chờn (30–50% lỗi) vẫn đáng gọi, vì gọi lại là được; chỉ ngắt khi gần như không lời gọi nào qua. */
    static final int WINDOW = 20;
    static final int FAILURES_TO_OPEN = 16;

    enum Permit {
        NORMAL, PROBE, REFUSED
    }

    private final long openNanos;
    private final LongSupplier nanoTime;
    private final boolean[] failed = new boolean[WINDOW];
    private int next;
    private int failures;
    private boolean open;
    private boolean probing;
    private long retryAt;

    GatewayBreaker(Duration openFor, LongSupplier nanoTime) {
        this.openNanos = openFor.toNanos();
        this.nanoTime = nanoTime;
    }

    /** Được phép gọi thì phải báo kết quả lại bằng {@link #done}. */
    synchronized Permit tryAcquire() {
        if (!open) {
            return Permit.NORMAL;
        }
        if (probing || nanoTime.getAsLong() - retryAt < 0) {
            return Permit.REFUSED;
        }
        probing = true;
        return Permit.PROBE;
    }

    synchronized void done(Permit permit, boolean ok) {
        if (permit == Permit.PROBE) {
            probing = false;
            if (ok) {
                open = false;
                failures = 0;
                next = 0;
                Arrays.fill(failed, false);
                log.info("The payment gateway answers again");
            } else {
                retryAt = nanoTime.getAsLong() + openNanos;
            }
            return;
        }
        if (open) {
            return; // gọi từ trước lúc ngắt, giờ mới có kết quả
        }
        failures += (ok ? 0 : 1) - (failed[next] ? 1 : 0);
        failed[next] = !ok;
        next = (next + 1) % WINDOW;
        if (failures >= FAILURES_TO_OPEN) {
            open = true;
            retryAt = nanoTime.getAsLong() + openNanos;
            log.error("The payment gateway failed {} of the last {} calls: not calling it for a while", failures, WINDOW);
        }
    }

    synchronized boolean isOpen() {
        return open;
    }
}
