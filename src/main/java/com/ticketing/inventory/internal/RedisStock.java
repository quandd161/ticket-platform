package com.ticketing.inventory.internal;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * Kho vé đứng ở Redis (v3). Mỗi thay đổi kho và event tương ứng nằm trong cùng một Lua script, nên không thể trừ kho
 * mà mất event. Các key:
 * <ul>
 * <li>{@code ga:<id>} hash: perf, available, unsettled (số event chưa ghi xong vào DB), version (tăng mỗi lần đổi kho)</li>
 * <li>{@code hold:<id>} hash và {@code idem:<user>:<key>}: có TTL dài hơn thời hạn hold</li>
 * <li>{@code ga:events} stream: event chờ {@link EventRelay} gửi sang Kafka</li>
 * </ul>
 * Script đụng nhiều key khác hash slot: chỉ dùng với Redis một node, chưa dùng được với Redis Cluster.
 */
@Component
@V3Only
class RedisStock {

    static final String EVENTS = "ga:events";
    private static final String KNOWN = "ga:known";
    /** Hold ở Redis sống lâu hơn thời hạn giữ vé, để huỷ/hết hạn/ghi DB trễ vẫn thấy nó. */
    private static final Duration KEEP_AFTER_EXPIRY = Duration.ofHours(1);

    enum Outcome {
        OK, REPLAY, NOT_LOADED, WRONG_PERFORMANCE, SOLD_OUT
    }

    record Reservation(Outcome outcome, String replayedHoldId) {
    }

    enum EndOutcome {
        OK, MISSING, NOT_ACTIVE
    }

    record Level(long performanceId, int available, int unsettled, long version) {
    }

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> RESERVE = new DefaultRedisScript<>("""
            local old = redis.call('GET', KEYS[3])
            if old then return {'REPLAY', old} end
            local s = redis.call('HMGET', KEYS[1], 'perf', 'available')
            if not s[1] then return {'NOT_LOADED', ''} end
            if s[1] ~= ARGV[1] then return {'WRONG_PERFORMANCE', ''} end
            if tonumber(s[2]) < tonumber(ARGV[2]) then return {'SOLD_OUT', ''} end
            redis.call('HINCRBY', KEYS[1], 'available', -tonumber(ARGV[2]))
            redis.call('HINCRBY', KEYS[1], 'unsettled', 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            redis.call('HSET', KEYS[2], 'status', 'ACTIVE', 'ga', ARGV[3], 'perf', ARGV[1], 'qty', ARGV[2],
                       'user', ARGV[5], 'key', ARGV[6], 'expires', ARGV[7], 'created', ARGV[8])
            redis.call('PEXPIRE', KEYS[2], ARGV[9])
            redis.call('SET', KEYS[3], ARGV[4], 'PX', ARGV[9])
            redis.call('XADD', KEYS[4], '*', 'ga', ARGV[3], 'event', ARGV[10])
            return {'OK', ''}
            """, List.class);

    /** ACTIVE → trạng thái cuối, trả kho và ghi event. Chạy lặp không trả kho hai lần. */
    private static final RedisScript<String> END = new DefaultRedisScript<>("""
            local h = redis.call('HMGET', KEYS[2], 'status', 'qty')
            if not h[1] then return 'MISSING' end
            if h[1] ~= 'ACTIVE' then return 'NOT_ACTIVE' end
            redis.call('HSET', KEYS[2], 'status', ARGV[1])
            if redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('HINCRBY', KEYS[1], 'available', h[2])
                redis.call('HINCRBY', KEYS[1], 'unsettled', 1)
                redis.call('HINCRBY', KEYS[1], 'version', 1)
            end
            redis.call('XADD', KEYS[3], '*', 'ga', ARGV[2], 'event', ARGV[3])
            return 'OK'
            """, String.class);

    /** Đánh dấu các event đã ghi xong vào DB. Cờ theo (hold, loại event) nên nhận trùng không trừ hai lần. */
    private static final RedisScript<Long> SETTLE = new DefaultRedisScript<>("""
            local n = 0
            for i = 2, #KEYS do
                if redis.call('EXISTS', KEYS[i]) == 1 and redis.call('HSETNX', KEYS[i], 'settled:' .. ARGV[i - 1], '1') == 1 then
                    n = n + 1
                end
            end
            local u = tonumber(redis.call('HGET', KEYS[1], 'unsettled') or '0')
            if n > 0 and u > 0 then redis.call('HINCRBY', KEYS[1], 'unsettled', -math.min(n, u)) end
            return n
            """, Long.class);

    /** DB từ chối một hold mà Redis đã nhận. ARGV[1] = '1': trả vé về Redis. */
    private static final RedisScript<Long> REJECT = new DefaultRedisScript<>("""
            local h = redis.call('HMGET', KEYS[2], 'status', 'qty')
            if h[1] ~= 'ACTIVE' then return 0 end
            redis.call('HSET', KEYS[2], 'status', 'RELEASED')
            if ARGV[1] == '1' and redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('HINCRBY', KEYS[1], 'available', h[2])
                redis.call('HINCRBY', KEYS[1], 'version', 1)
            end
            return 1
            """, Long.class);

    private static final RedisScript<Long> LOAD = new DefaultRedisScript<>("""
            redis.call('SADD', KEYS[2], ARGV[3])
            if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            redis.call('HSET', KEYS[1], 'perf', ARGV[1], 'available', ARGV[2], 'unsettled', 0, 'version', 0)
            return 1
            """, Long.class);

    /** Chỉ sửa khi kho không đổi từ lúc đọc (cùng version) và không còn event đang bay. */
    private static final RedisScript<Long> REPAIR = new DefaultRedisScript<>("""
            local s = redis.call('HMGET', KEYS[1], 'version', 'unsettled')
            if s[1] ~= ARGV[1] or s[2] ~= '0' then return 0 end
            redis.call('HSET', KEYS[1], 'available', ARGV[2])
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;

    RedisStock(StringRedisTemplate redis, JsonMapper json) {
        this.redis = redis;
        this.json = json;
    }

    Reservation reserve(Hold h, Instant now) {
        Hold.Item item = h.items().getFirst();
        String ga = item.gaInventoryId().toString();
        long ttlMs = Math.max(0, Duration.between(now, h.expiresAt()).toMillis()) + KEEP_AFTER_EXPIRY.toMillis();
        List<?> r = redis.execute(RESERVE,
                List.of(stockKey(item.gaInventoryId()), holdKey(h.id()), "idem:" + h.userId() + ":" + h.idempotencyKey(), EVENTS),
                Long.toString(h.performanceId()), Integer.toString(item.quantity()), ga, h.id().toString(),
                Long.toString(h.userId()), h.idempotencyKey(), Long.toString(h.expiresAt().toEpochMilli()),
                Long.toString(h.createdAt().toEpochMilli()), Long.toString(ttlMs),
                json.writeValueAsString(HoldEvent.of(HoldEvent.Type.RESERVED, h)));
        return new Reservation(Outcome.valueOf((String) r.get(0)), (String) r.get(1));
    }

    /** @param type RELEASED hoặc EXPIRED */
    EndOutcome end(Hold h, HoldEvent.Type type) {
        long ga = h.items().getFirst().gaInventoryId();
        return EndOutcome.valueOf(redis.execute(END, List.of(stockKey(ga), holdKey(h.id()), EVENTS),
                type.name(), Long.toString(ga), json.writeValueAsString(HoldEvent.of(type, h))));
    }

    void settle(long gaInventoryId, List<HoldEvent> events) {
        List<String> keys = new ArrayList<>(List.of(stockKey(gaInventoryId)));
        events.forEach(e -> keys.add(holdKey(e.holdId())));
        redis.execute(SETTLE, keys, events.stream().map(e -> e.type().name()).toArray());
    }

    void reject(HoldEvent e, boolean returnStock) {
        redis.execute(REJECT, List.of(stockKey(e.gaInventoryId()), holdKey(e.holdId())), returnStock ? "1" : "0");
    }

    /** Nạp kho từ DB nếu Redis chưa có. */
    void load(long gaInventoryId, long performanceId, int available) {
        redis.execute(LOAD, List.of(stockKey(gaInventoryId), KNOWN), Long.toString(performanceId),
                Integer.toString(available), Long.toString(gaInventoryId));
    }

    boolean repair(long gaInventoryId, long expectedVersion, int available) {
        return redis.execute(REPAIR, List.of(stockKey(gaInventoryId)), Long.toString(expectedVersion),
                Integer.toString(available)) == 1;
    }

    Optional<Level> level(long gaInventoryId) {
        Map<String, String> m = redis.<String, String>opsForHash().entries(stockKey(gaInventoryId));
        return m.isEmpty() ? Optional.empty() : Optional.of(new Level(Long.parseLong(m.get("perf")),
                Integer.parseInt(m.get("available")), Integer.parseInt(m.get("unsettled")), Long.parseLong(m.get("version"))));
    }

    List<Long> knownInventories() {
        Set<String> ids = redis.opsForSet().members(KNOWN);
        return ids == null ? List.of() : ids.stream().map(Long::valueOf).sorted().toList();
    }

    Optional<Hold> findHold(UUID id) {
        Map<String, String> m = redis.<String, String>opsForHash().entries(holdKey(id));
        return m.isEmpty() ? Optional.empty() : Optional.of(new Hold(id, Long.parseLong(m.get("perf")),
                Long.parseLong(m.get("user")), Hold.Status.valueOf(m.get("status")), m.get("key"),
                Instant.ofEpochMilli(Long.parseLong(m.get("expires"))), Instant.ofEpochMilli(Long.parseLong(m.get("created"))),
                List.of(new Hold.Item(null, Long.valueOf(m.get("ga")), Integer.parseInt(m.get("qty")), null))));
    }

    private static String stockKey(long gaInventoryId) {
        return "ga:" + gaInventoryId;
    }

    private static String holdKey(UUID id) {
        return "hold:" + id;
    }
}
