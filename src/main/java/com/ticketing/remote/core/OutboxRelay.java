package com.ticketing.remote.core;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.shared.Topics;
import com.ticketing.shared.TraceLink;

/** Gửi outbox sang Kafka, chỉ xoá sau khi Kafka xác nhận cả lô (at-least-once: chết ở giữa thì gửi lại, bên nhận chịu được trùng). */
@Component
class OutboxRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH = 500;
    private static final long POLL_MS = 500;

    private final Outbox outbox;
    private final KafkaTemplate<String, String> kafka;
    private final Topics topics;
    private final TransactionTemplate tx;
    private final TraceLink trace;
    private volatile boolean running;
    private Thread thread;

    OutboxRelay(Outbox outbox, KafkaTemplate<String, String> kafka, Topics topics, TransactionTemplate tx, TraceLink trace) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.topics = topics;
        this.tx = tx;
        this.trace = trace;
    }

    @Override
    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("outbox-relay").start(this::loop);
    }

    @Override
    public void stop() {
        running = false;
        try {
            thread.join(Duration.ofSeconds(5)); // không kịp thì lần sau gửi lại
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        while (running) {
            try {
                Integer sent = tx.execute(status -> relayBatch());
                if (sent == null || sent < BATCH) {
                    outbox.awaitMore(POLL_MS);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (running) {
                    log.warn("Outbox relay failed, batch will be resent: {}", e.toString());
                    pause();
                }
            }
        }
    }

    private int relayBatch() {
        if (!outbox.tryLock()) {
            return 0;
        }
        var batch = outbox.oldest(BATCH);
        if (!batch.isEmpty()) {
            CompletableFuture.allOf(batch.stream()
                    .map(m -> trace.resume(m.traceparent(), "outbox", () -> kafka.send(topics.name(m.topic()), m.key(), m.payload())))
                    .toArray(CompletableFuture[]::new)).join();
            outbox.delete(batch);
        }
        return batch.size();
    }

    private static void pause() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
