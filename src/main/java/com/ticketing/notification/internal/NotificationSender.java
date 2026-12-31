package com.ticketing.notification.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.identity.UserDirectory;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.notification.internal.NotificationQueue.Claimed;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Gửi hàng đợi với tốc độ nhà cung cấp cho phép. Mỗi vòng chỉ nhận số việc gửi được ngay, nên một đợt nhắc nửa triệu người không chắn đường
 * thư báo vé: thư đó đi ở vòng kế tiếp.
 */
@Component
class NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(NotificationSender.class);

    private static final int CLEANUP_BATCH = 5_000;

    private final NotificationQueue queue;
    private final MailProvider provider;
    private final UserDirectory users;
    private final NotificationProperties props;
    private final Clock clock;
    private final MeterRegistry meters;
    /** Token bucket: hồi {@code ratePerSecond} mỗi giây, dồn tối đa nửa giây. Chỉ luồng của job này dùng. */
    private double permits;
    private long refilledAt = System.nanoTime();

    NotificationSender(NotificationQueue queue, MailProvider provider, UserDirectory users, NotificationProperties props, Clock clock,
            MeterRegistry meters) {
        this.queue = queue;
        this.provider = provider;
        this.users = users;
        this.props = props;
        this.clock = clock;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${ticketing.notification.interval}")
    void sendDue() {
        long nanos = System.nanoTime();
        permits = Math.min(Math.max(1, props.ratePerSecond() / 2.0), permits + (nanos - refilledAt) / 1e9 * props.ratePerSecond());
        refilledAt = nanos;
        int budget = (int) permits;
        if (budget == 0) {
            return;
        }
        Instant now = clock.instant();
        Instant lease = now.plus(props.lease());
        List<Claimed> batch = new ArrayList<>(queue.claim(Priority.HIGH, now, lease, budget));
        if (batch.size() < budget) {
            batch.addAll(queue.claim(Priority.BULK, now, lease, budget - batch.size()));
        }
        permits -= batch.size();
        if (!batch.isEmpty()) {
            send(batch, now);
        }
    }

    /** Từng lô nhỏ, để không giữ khoá lâu và không dồn WAL. */
    @Scheduled(fixedDelayString = "${ticketing.notification.cleanup-interval}")
    void forgetOld() {
        Instant before = clock.instant().minus(props.keepFor());
        int deleted;
        do {
            deleted = queue.deleteFinished(before, CLEANUP_BATCH);
        } while (deleted == CLEANUP_BATCH);
    }

    private void send(List<Claimed> batch, Instant now) {
        var expired = batch.stream().filter(c -> c.expiresAt() != null && !c.expiresAt().isAfter(now)).toList();
        finish(expired.stream().map(Claimed::id).toList(), "EXPIRED", null);
        var live = batch.stream().filter(c -> !expired.contains(c)).toList();
        var contacts = users.emails(live.stream().map(Claimed::userId).distinct().toList());
        var sent = new ConcurrentLinkedQueue<UUID>();
        try (var workers = Executors.newFixedThreadPool(props.concurrency(), Thread.ofVirtual().factory())) {
            for (Claimed c : live) {
                workers.execute(() -> {
                    try {
                        String to = contacts.askLater().contains(c.userId()) ? null : contacts.emails().get(c.userId());
                        var result = to == null ? new MailProvider.Result(contacts.askLater().contains(c.userId()), "no email address")
                                : provider.send(c.id(), to, c.subject(), c.body());
                        if (result.error() == null) {
                            sent.add(c.id());
                        } else {
                            failed(c, result);
                        }
                    } catch (RuntimeException e) {
                        log.warn("Notification {} will be sent again when its lease ends: {}", c.id(), e.toString());
                    }
                });
            }
        }
        finish(sent, "SENT", null);
    }

    private void failed(Claimed c, MailProvider.Result result) {
        if (!result.retryable() || c.attempts() >= props.maxAttempts()) {
            log.warn("Gave up on notification {} after {} attempts: {}", c.id(), c.attempts(), result.error());
            finish(List.of(c.id()), "FAILED", result.error());
        } else {
            queue.retryAt(c.id(), clock.instant().plus(Duration.ofSeconds(1L << Math.min(c.attempts() - 1, 6))), result.error());
            count("retried", 1);
        }
    }

    private void finish(Collection<UUID> ids, String status, String error) {
        queue.finish(ids, status, error);
        count(status.toLowerCase(), ids.size());
    }

    private void count(String outcome, int n) {
        if (n > 0) {
            meters.counter("ticketing.notifications", "outcome", outcome).increment(n);
        }
    }
}
