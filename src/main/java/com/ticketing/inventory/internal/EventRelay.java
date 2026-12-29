package com.ticketing.inventory.internal;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.ticketing.shared.Topics;

/**
 * Chuyển event từ Redis stream sang Kafka, chỉ xoá khỏi stream sau khi Kafka xác nhận cả lô (at-least-once).
 * Lỗi giữa chừng → gửi lại cả lô theo đúng thứ tự; consumer chịu được trùng.
 * Nhiều instance: khoá Redis để thường chỉ một instance chạy. Khoá lỏng cũng chỉ gây gửi trùng.
 */
@Component
@V3Only
class EventRelay implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(EventRelay.class);
    private static final String LOCK = "ga:relay-lock";
    /** Giành hoặc giữ tiếp khoá. Phải được cả khi Redis đầy: relay đứng thì stream không vơi, và hold không bao giờ tới Postgres (ADR-0027). */
    private static final RedisScript<Long> TAKE_LOCK = new DefaultRedisScript<>(RedisStock.EVEN_WHEN_FULL + """
            local owner = redis.call('GET', KEYS[1])
            if owner and owner ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            return 1
            """, Long.class);
    private static final RedisScript<Long> RELEASE_LOCK = new DefaultRedisScript<>(RedisStock.EVEN_WHEN_FULL + """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('DEL', KEYS[1])
            """, Long.class);
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);
    private static final int BATCH = 1000;

    private final StringRedisTemplate redis;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final String me = UUID.randomUUID().toString();
    private volatile boolean running;
    private Thread thread;

    EventRelay(StringRedisTemplate redis, KafkaTemplate<String, String> kafka, Topics topics) {
        this.redis = redis;
        this.kafka = kafka;
        this.topic = topics.name(LedgerWriter.TOPIC);
    }

    @Override
    public void start() {
        running = true;
        thread = Thread.ofVirtual().name("event-relay").start(this::loop);
    }

    @Override
    public void stop() {
        running = false;
        try {
            thread.join(Duration.ofSeconds(5)); // để lô đang gửi hoàn tất; không kịp thì lần sau gửi lại
            if (!thread.isAlive()) {
                redis.execute(RELEASE_LOCK, List.of(LOCK), me); // instance khác làm tiếp ngay, khỏi chờ khoá hết hạn
            }
        } catch (DataAccessException e) {
            log.info("Relay lock not released, it expires in {}: {}", LOCK_TTL, e.toString());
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
                if (!holdLock()) {
                    Thread.sleep(1000);
                } else if (relayBatch() == 0) {
                    Thread.sleep(10);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (running) {
                    log.warn("Event relay failed, batch will be resent: {}", e.toString());
                    pause();
                }
            }
        }
    }

    private int relayBatch() {
        List<MapRecord<String, String, String>> records = redis.<String, String>opsForStream()
                .range(RedisStock.EVENTS, Range.unbounded(), Limit.limit().count(BATCH));
        if (records == null || records.isEmpty()) {
            return 0;
        }
        CompletableFuture<?>[] sent = records.stream()
                .map(r -> kafka.send(topic, key(r), r.getValue().get("event")))
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(sent).join();
        redis.opsForStream().delete(RedisStock.EVENTS, records.stream().map(MapRecord::getId).toArray(RecordId[]::new));
        return records.size();
    }

    /** Event còn sót trong stream từ bản trước chỉ có trường {@code ga}. */
    private static String key(MapRecord<String, String, String> r) {
        return r.getValue().getOrDefault("key", r.getValue().get("ga"));
    }

    private boolean holdLock() {
        return redis.execute(TAKE_LOCK, List.of(LOCK), me, Long.toString(LOCK_TTL.toMillis())) == 1;
    }

    private static void pause() {
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
