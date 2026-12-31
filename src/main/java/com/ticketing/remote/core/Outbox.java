package com.ticketing.remote.core;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.ticketing.shared.Ids;
import com.ticketing.shared.TraceLink;

/**
 * Transactional outbox: message được ghi cùng transaction với thay đổi nghiệp vụ, nên không có chuyện đổi rồi mà quên gửi, hay gửi rồi
 * mà rollback. {@link OutboxRelay} gửi sang Kafka sau COMMIT.
 */
@Repository
class Outbox {

    /** Khoá tư vấn của Postgres: chỉ một instance gửi tại một thời điểm, để giữ thứ tự. */
    private static final long RELAY_LOCK = 0x6F7574626F78L;

    record Message(UUID id, String key, String topic, String payload, String traceparent) {
    }

    private final JdbcClient jdbc;
    private final TraceLink trace;
    private final Semaphore wake = new Semaphore(0);

    Outbox(JdbcClient jdbc, TraceLink trace) {
        this.jdbc = jdbc;
        this.trace = trace;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void add(String topic, String aggregateType, UUID key, String payload) {
        jdbc.sql("INSERT INTO outbox_event (id, aggregate_type, aggregate_id, event_type, payload, traceparent) VALUES (?, ?, ?, ?, ?::jsonb, ?)")
                .params(Ids.uuidV7(), aggregateType, key.toString(), topic, payload, trace.current()).update();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                wake.release();
            }
        });
    }

    /** Chờ tới khi instance này vừa ghi thêm message, hoặc hết giờ (instance khác có thể đã ghi rồi chết). */
    void awaitMore(long millis) throws InterruptedException {
        if (wake.tryAcquire(millis, TimeUnit.MILLISECONDS)) {
            wake.drainPermits();
        }
    }

    // ---------- gọi trong transaction của relay ----------

    boolean tryLock() {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(?)").param(RELAY_LOCK).query(Boolean.class).single();
    }

    List<Message> oldest(int limit) {
        return jdbc.sql("SELECT id, aggregate_id, event_type, payload, traceparent FROM outbox_event ORDER BY id LIMIT ?").param(limit)
                .query((rs, i) -> new Message(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5))).list();
    }

    void delete(List<Message> sent) {
        jdbc.sql("DELETE FROM outbox_event WHERE id = ANY(?)")
                .param(new SqlArrayValue("uuid", sent.stream().map(Message::id).toArray())).update();
    }
}
