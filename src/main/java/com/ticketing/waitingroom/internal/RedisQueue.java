package com.ticketing.waitingroom.internal;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.ticketing.waitingroom.Room;

/**
 * Hàng đợi của từng suất diễn. Các key (cùng hash slot):
 * <ul>
 * <li>{@code wr:{perf}:queue} sorted set người đang chờ. Vào trước giờ mở: điểm ngẫu nhiên trong [0, 1). Vào sau: điểm là giờ vào,
 * nên luôn đứng sau người vào trước giờ mở và theo thứ tự đến trước</li>
 * <li>{@code wr:{perf}:active} sorted set người đang có pass, điểm là hạn của pass</li>
 * <li>{@code wr:{perf}:meta} hash: admitted (tổng số người đã cho vào), tokens và last (token bucket)</li>
 * </ul>
 * Mọi mốc giờ lấy từ đồng hồ của Redis, nên các instance lệch giờ nhau không ảnh hưởng.
 */
@Component
class RedisQueue {

    /** Không ai vào trong chừng này thì hàng đợi tự biến mất. */
    private static final Duration KEEP = Duration.ofDays(1);

    /**
     * Số thứ tự của một người = số người đã cho vào + vị trí trong hàng. Sau giờ mở không ai chen được lên trước nên số này
     * không đổi: client tự tính còn bao nhiêu người phía trước từ một con số công khai ({@code admitted}).
     */
    private static final String LOOK_UP = """
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local function find()
                local pass = redis.call('ZSCORE', KEYS[2], ARGV[1])
                if pass and tonumber(pass) > now then return {2, tonumber(pass), now, 0} end
                local rank = redis.call('ZRANK', KEYS[1], ARGV[1])
                if not rank then return {0, 0, now, 0} end
                return {1, tonumber(redis.call('HGET', KEYS[3], 'admitted') or '0') + rank + 1, now, redis.call('ZCARD', KEYS[1])}
            end
            """;

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> FIND = new DefaultRedisScript<>(LOOK_UP + "return find()", List.class);

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> JOIN = new DefaultRedisScript<>(LOOK_UP + """
            local known = find()
            if known[1] ~= 0 then return known end
            local score = ARGV[3]
            if now >= tonumber(ARGV[2]) then score = string.format('%.3f', t[1] * 1000 + t[2] / 1000) end
            redis.call('ZADD', KEYS[1], score, ARGV[1])
            for _, key in ipairs(KEYS) do redis.call('PEXPIRE', key, ARGV[4]) end
            return find()
            """, List.class);

    /**
     * Cho vào theo token bucket (dồn tối đa 1 giây) và không quá maxActive người cùng lúc. Trạng thái nằm ở Redis nên bao nhiêu
     * instance cùng gọi thì tổng tốc độ vẫn vậy. Trả về tổng số người đã cho vào. Redis đầy vẫn chạy (allow-oom, ADR-0027): chỉ người mới bị từ chối.
     */
    private static final RedisScript<Long> ADMIT = new DefaultRedisScript<>("""
            #!lua flags=allow-oom
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local m = redis.call('HMGET', KEYS[3], 'admitted', 'tokens', 'last')
            local admitted = tonumber(m[1] or '0')
            if now < tonumber(ARGV[1]) then return admitted end
            local rate = tonumber(ARGV[2])
            local tokens = m[3] and math.min(rate, tonumber(m[2]) + (now - tonumber(m[3])) * rate / 1000) or rate
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            local n = math.min(math.floor(tokens), tonumber(ARGV[3]) - redis.call('ZCARD', KEYS[2]))
            if n > 0 then
                local popped = redis.call('ZPOPMIN', KEYS[1], n)
                for i = 1, #popped, 2 do redis.call('ZADD', KEYS[2], now + tonumber(ARGV[4]), popped[i]) end
                n = #popped / 2
                tokens = tokens - n
                admitted = admitted + n
            end
            redis.call('HSET', KEYS[3], 'admitted', admitted, 'tokens', tostring(tokens), 'last', now)
            for _, key in ipairs(KEYS) do redis.call('PEXPIRE', key, ARGV[5]) end
            return admitted
            """, Long.class);

    enum State {
        ABSENT, WAITING, ADMITTED
    }

    /**
     * @param value   WAITING: số thứ tự; ADMITTED: hạn của pass (epoch ms)
     * @param waiting WAITING: số người đang trong hàng
     */
    record Entry(State state, long value, long nowMs, long waiting) {
    }

    private final StringRedisTemplate redis;

    RedisQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Vào hàng. Đã có trong hàng hoặc đang có pass thì giữ nguyên chỗ. */
    Entry join(Room room, long userId) {
        return entry(redis.execute(JOIN, keys(room.performanceId()), Long.toString(userId),
                Long.toString(room.opensAt().toEpochMilli()), Double.toString(ThreadLocalRandom.current().nextDouble()),
                Long.toString(KEEP.toMillis())));
    }

    Entry find(long performanceId, long userId) {
        return entry(redis.execute(FIND, keys(performanceId), Long.toString(userId)));
    }

    long admit(Room room) {
        return redis.execute(ADMIT, keys(room.performanceId()), Long.toString(room.opensAt().toEpochMilli()),
                Integer.toString(room.admitPerSecond()), Integer.toString(room.maxActive()),
                Long.toString(room.passTtl().toMillis()), Long.toString(KEEP.toMillis()));
    }

    private static Entry entry(List<?> r) {
        return new Entry(State.values()[((Number) r.get(0)).intValue()], ((Number) r.get(1)).longValue(),
                ((Number) r.get(2)).longValue(), ((Number) r.get(3)).longValue());
    }

    private static List<String> keys(long performanceId) {
        String prefix = "wr:{" + performanceId + "}:";
        return List.of(prefix + "queue", prefix + "active", prefix + "meta");
    }
}
