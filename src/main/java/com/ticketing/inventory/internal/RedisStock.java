package com.ticketing.inventory.internal;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.ticketing.campaign.SalePhase;

import tools.jackson.databind.json.JsonMapper;

/**
 * Kho vé đứng ở Redis (v3). Mỗi thay đổi kho và event tương ứng nằm trong cùng một Lua script, nên không thể trừ kho
 * mà mất event. Các key:
 * <ul>
 * <li>{@code ga:<id>} hash: perf, available, unsettled (số event chưa ghi xong vào DB), version (tăng mỗi lần đổi kho)</li>
 * <li>{@code hold:<id>} hash và {@code idem:<user>:<key>}: có TTL dài hơn thời hạn hold. Hold đã xong và đã ghi vào Postgres thì hash rời đi sau
 * {@link #KEEP_AFTER_SETTLED}; thiếu nó thì hỏi Postgres. {@code idem} phải ở lại, nếu không bản gửi trùng thành một hold mới</li>
 * <li>{@code quota:<phase>:<user>}: số vé user đang chiếm trong đợt bán, sống tới khi mọi hold của đợt đã xong. Thiếu key
 * = 0; nếu thiếu vì Redis mất dữ liệu thì {@link LedgerWriter} chặn hold vượt giới hạn ở DB</li>
 * <li>{@code returned:<ticket>} hash: vé đã về kho, để lệnh trả đến lần nữa không cộng thêm</li>
 * <li>{@code ga:events} stream: event chờ {@link EventRelay} gửi sang Kafka, kèm key Kafka</li>
 * </ul>
 * Redis đầy ({@code maxmemory}) thì từ chối hold mới, còn script nào đưa việc dở dang tới cùng thì vẫn chạy: xem {@link #EVEN_WHEN_FULL}.
 * <p>
 * Script đụng nhiều key khác hash slot: chỉ dùng với Redis một node, chưa dùng được với Redis Cluster.
 */
@Component
@V3Only
class RedisStock {

    static final String EVENTS = "ga:events";
    private static final String KNOWN = "ga:known";
    /** Hold ở Redis sống lâu hơn thời hạn giữ vé, để huỷ/hết hạn/ghi DB trễ vẫn thấy nó. */
    private static final Duration KEEP_AFTER_EXPIRY = Duration.ofHours(1);

    /**
     * Kết cục của hold đã nằm trong Postgres: hash không còn cần nữa, giữ thêm chút để khỏi hỏi DB ngay sau đó. Ngắn vì lúc bán nhanh, mỗi giây ở đây là
     * hàng nghìn hash. Đây là thứ làm Redis vơi được khi đầy vì hold (ADR-0027).
     */
    private static final Duration KEEP_AFTER_SETTLED = Duration.ofSeconds(10);

    /** Dài hơn nhiều so với một lần ghi DB (chờ connection 5 giây). Hết hạn khi app chết giữa chừng. */
    private static final Duration CLAIM_TTL = Duration.ofSeconds(30);

    /** Lệnh trả vé được gửi lại trong vòng vài giây tới vài phút; quá chừng này thì bảng returned_ticket chặn ở DB và đối soát sửa lại Redis. */
    private static final Duration KEEP_RETURNED = Duration.ofDays(1);

    /**
     * Đặt ở đầu script trả vé, chốt bán, ghi sổ: chạy cả khi Redis đã đầy (ADR-0027). Chúng thêm rất ít, và chính chúng giải phóng bộ nhớ và kho.
     * Script tạo hold mới thì không có dòng này: Redis từ chối ngay từ lệnh ghi đầu, nên không trừ kho dở dang.
     */
    static final String EVEN_WHEN_FULL = "#!lua flags=allow-oom\n";

    enum Outcome {
        OK, REPLAY, NOT_LOADED, WRONG_PERFORMANCE, SOLD_OUT, LIMIT_EXCEEDED
    }

    record Reservation(Outcome outcome, String replayedHoldId) {
    }

    enum EndOutcome {
        OK, MISSING, NOT_ACTIVE, IN_CHECKOUT
    }

    enum ConvertOutcome {
        OK, MISSING, NOT_ACTIVE,
        /** Hold chưa ghi xong vào Postgres, nên vẫn có thể bị {@link LedgerWriter} từ chối. */
        NOT_SETTLED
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
            if tonumber(redis.call('GET', KEYS[5]) or '0') + tonumber(ARGV[2]) > tonumber(ARGV[12]) then
                return {'LIMIT_EXCEEDED', ''}
            end
            redis.call('INCRBY', KEYS[5], ARGV[2])
            redis.call('PEXPIREAT', KEYS[5], ARGV[13])
            redis.call('HINCRBY', KEYS[1], 'available', -tonumber(ARGV[2]))
            redis.call('HINCRBY', KEYS[1], 'unsettled', 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            redis.call('HSET', KEYS[2], 'status', 'ACTIVE', 'ga', ARGV[3], 'perf', ARGV[1], 'qty', ARGV[2],
                       'user', ARGV[5], 'key', ARGV[6], 'expires', ARGV[7], 'created', ARGV[8], 'phase', ARGV[11])
            redis.call('PEXPIRE', KEYS[2], ARGV[9])
            redis.call('SET', KEYS[3], ARGV[4], 'PX', ARGV[9])
            redis.call('XADD', KEYS[4], '*', 'key', ARGV[1], 'event', ARGV[10])
            return {'OK', ''}
            """, List.class);

    /** Hàm Lua dùng chung: trả quota, không xuống dưới 0. Về 0 thì xoá key: thiếu key cũng là 0. Key thiếu (hold cũ không có đợt bán, đã hết hạn) → bỏ qua. */
    private static final String GIVE_BACK_QUOTA = """
            local function giveBackQuota(key, qty)
                local used = tonumber(redis.call('GET', key) or '0')
                if used > tonumber(qty) then redis.call('DECRBY', key, qty) elseif used > 0 then redis.call('DEL', key) end
            end
            """;

    /** Gắn hold với một đơn; lần gọi sau trả về đơn của lần đầu. '' = không có hold, '-' = hold hết hiệu lực. */
    private static final RedisScript<String> CHECKOUT = new DefaultRedisScript<>(EVEN_WHEN_FULL + """
            local h = redis.call('HMGET', KEYS[1], 'status', 'expires')
            if not h[1] then return '' end
            if h[1] ~= 'ACTIVE' or tonumber(h[2]) <= tonumber(ARGV[2]) then return '-' end
            redis.call('HSETNX', KEYS[1], 'order', ARGV[1])
            return redis.call('HGET', KEYS[1], 'order')
            """, String.class);

    /** ACTIVE → CONVERTED và ghi event. Kho không đổi, nhưng tính là event chưa ghi để đối soát chờ nó. */
    private static final RedisScript<String> CONVERT = new DefaultRedisScript<>(EVEN_WHEN_FULL + """
            local h = redis.call('HMGET', KEYS[2], 'status', 'settled:RESERVED')
            if not h[1] then return 'MISSING' end
            if h[1] == 'CONVERTED' then return 'OK' end
            if h[1] ~= 'ACTIVE' then return 'NOT_ACTIVE' end
            if not h[2] then return 'NOT_SETTLED' end
            redis.call('HSET', KEYS[2], 'status', 'CONVERTED')
            if redis.call('EXISTS', KEYS[1]) == 1 then redis.call('HINCRBY', KEYS[1], 'unsettled', 1) end
            redis.call('XADD', KEYS[3], '*', 'key', ARGV[1], 'event', ARGV[2])
            return 'OK'
            """, String.class);

    /** ACTIVE → trạng thái cuối, trả kho + quota và ghi event. Chạy lặp không trả kho hai lần. ARGV[4] = '1': do user huỷ, hold đã checkout thì từ chối. */
    private static final RedisScript<String> END = new DefaultRedisScript<>(EVEN_WHEN_FULL + GIVE_BACK_QUOTA + """
            local h = redis.call('HMGET', KEYS[2], 'status', 'qty', 'order')
            if not h[1] then return 'MISSING' end
            if h[1] ~= 'ACTIVE' then return 'NOT_ACTIVE' end
            if h[3] and ARGV[4] == '1' then return 'IN_CHECKOUT' end
            redis.call('HSET', KEYS[2], 'status', ARGV[1])
            if redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('HINCRBY', KEYS[1], 'available', h[2])
                redis.call('HINCRBY', KEYS[1], 'unsettled', 1)
                redis.call('HINCRBY', KEYS[1], 'version', 1)
            end
            giveBackQuota(KEYS[4], h[2])
            redis.call('XADD', KEYS[3], '*', 'key', ARGV[2], 'event', ARGV[3])
            return 'OK'
            """, String.class);

    /** Một vé đã bán về lại kho. Hold có thể đã hết TTL từ lâu, nên khử trùng bằng key riêng của vé. */
    private static final RedisScript<Long> RETURN = new DefaultRedisScript<>(EVEN_WHEN_FULL + GIVE_BACK_QUOTA + """
            if redis.call('HSETNX', KEYS[2], 'ga', ARGV[1]) == 0 then return 0 end
            redis.call('PEXPIRE', KEYS[2], ARGV[2])
            if redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('HINCRBY', KEYS[1], 'available', 1)
                redis.call('HINCRBY', KEYS[1], 'unsettled', 1)
                redis.call('HINCRBY', KEYS[1], 'version', 1)
            end
            giveBackQuota(KEYS[4], 1)
            redis.call('XADD', KEYS[3], '*', 'key', ARGV[3], 'event', ARGV[4])
            return 1
            """, Long.class);

    /**
     * Đánh dấu các event đã ghi xong vào DB. Cờ theo (hold, loại event) nên nhận trùng không trừ hai lần. Event cuối của hold đã ghi xong thì cho hash rời đi
     * sớm; nhận trùng sau đó không thấy key nên cũng không trừ. Hold bị sổ từ chối không có event cuối, nên ở lại: Postgres không biết nó.
     */
    private static final RedisScript<Long> SETTLE = new DefaultRedisScript<>(EVEN_WHEN_FULL + """
            local n = 0
            local final = {RELEASED = true, EXPIRED = true, CONVERTED = true}
            for i = 2, #KEYS do
                if redis.call('EXISTS', KEYS[i]) == 1 and redis.call('HSETNX', KEYS[i], 'settled:' .. ARGV[i - 1], '1') == 1 then
                    n = n + 1
                    if final[ARGV[i - 1]] then redis.call('PEXPIRE', KEYS[i], ARGV[#ARGV], 'LT') end
                end
            end
            local u = tonumber(redis.call('HGET', KEYS[1], 'unsettled') or '0')
            if n > 0 and u > 0 then redis.call('HINCRBY', KEYS[1], 'unsettled', -math.min(n, u)) end
            return n
            """, Long.class);

    /** DB từ chối một hold mà Redis đã nhận. ARGV[1] = '1': trả vé về Redis; ARGV[2] = '1': trả quota. */
    private static final RedisScript<Long> REJECT = new DefaultRedisScript<>(EVEN_WHEN_FULL + GIVE_BACK_QUOTA + """
            local h = redis.call('HMGET', KEYS[2], 'status', 'qty')
            if h[1] ~= 'ACTIVE' then return 0 end
            redis.call('HSET', KEYS[2], 'status', 'RELEASED')
            if ARGV[1] == '1' and redis.call('EXISTS', KEYS[1]) == 1 then
                redis.call('HINCRBY', KEYS[1], 'available', h[2])
                redis.call('HINCRBY', KEYS[1], 'version', 1)
            end
            if ARGV[2] == '1' then giveBackQuota(KEYS[3], h[2]) end
            return 1
            """, Long.class);

    /**
     * Hold ghế nằm ở Postgres nhưng dùng chung giới hạn mỗi user với vé đứng, nên phải chiếm quota ở đây trước. Key
     * Idempotency được đặt tạm (TTL ngắn) để bản song song cùng key chờ kết quả thay vì bị tính vượt giới hạn.
     */
    private static final RedisScript<String> CLAIM = new DefaultRedisScript<>("""
            local old = redis.call('GET', KEYS[2])
            if old then return old end
            if tonumber(redis.call('GET', KEYS[1]) or '0') + tonumber(ARGV[1]) > tonumber(ARGV[2]) then return '-' end
            redis.call('INCRBY', KEYS[1], ARGV[1])
            redis.call('PEXPIREAT', KEYS[1], ARGV[3])
            redis.call('SET', KEYS[2], ARGV[4], 'PX', ARGV[5])
            return ''
            """, String.class);

    /** ARGV[2]: id hold của chính lần chiếm này, để không xoá key của request khác. '' = chỉ trả quota. */
    private static final RedisScript<Long> UNCLAIM = new DefaultRedisScript<>(EVEN_WHEN_FULL + GIVE_BACK_QUOTA + """
            giveBackQuota(KEYS[1], ARGV[1])
            if KEYS[2] and redis.call('GET', KEYS[2]) == ARGV[2] then redis.call('DEL', KEYS[2]) end
            return 1
            """, Long.class);

    private static final RedisScript<Long> LOAD = new DefaultRedisScript<>("""
            redis.call('SADD', KEYS[2], ARGV[3])
            if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            redis.call('HSET', KEYS[1], 'perf', ARGV[1], 'available', ARGV[2], 'unsettled', 0, 'version', 0)
            return 1
            """, Long.class);

    /** Chỉ sửa khi kho không đổi từ lúc đọc (cùng version) và không còn event đang bay. */
    private static final RedisScript<Long> REPAIR = new DefaultRedisScript<>(EVEN_WHEN_FULL + """
            local s = redis.call('HMGET', KEYS[1], 'version', 'unsettled')
            if s[1] ~= ARGV[1] or s[2] ~= '0' then return 0 end
            redis.call('HSET', KEYS[1], 'available', ARGV[2])
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return 1
            """, Long.class);

    /** Mốc đã đi hết đường mà kho không đổi từ lúc gửi: không còn event nào đang bay, bộ đếm có khác 0 cũng là đếm sai. */
    private static final RedisScript<Long> NOTHING_IN_FLIGHT = new DefaultRedisScript<>(EVEN_WHEN_FULL + """
            if redis.call('HGET', KEYS[1], 'version') ~= ARGV[1] then return 0 end
            redis.call('HSET', KEYS[1], 'unsettled', 0)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json;

    RedisStock(StringRedisTemplate redis, JsonMapper json) {
        this.redis = redis;
        this.json = json;
    }

    Reservation reserve(Hold h, SalePhase phase, Instant now) {
        Hold.Item item = h.items().getFirst();
        String ga = item.gaInventoryId().toString();
        long ttlMs = Math.max(0, Duration.between(now, h.expiresAt()).toMillis()) + KEEP_AFTER_EXPIRY.toMillis();
        long quotaUntilMs = quotaUntil(phase.endsAt(), Duration.between(now, h.expiresAt())).toEpochMilli();
        List<?> r = redis.execute(RESERVE,
                List.of(stockKey(item.gaInventoryId()), holdKey(h.id()), replayKey(h.userId(), h.idempotencyKey()), EVENTS,
                        quotaKey(phase.id(), h.userId())),
                Long.toString(h.performanceId()), Integer.toString(item.quantity()), ga, h.id().toString(),
                Long.toString(h.userId()), h.idempotencyKey(), Long.toString(h.expiresAt().toEpochMilli()),
                Long.toString(h.createdAt().toEpochMilli()), Long.toString(ttlMs),
                json.writeValueAsString(HoldEvent.reserved(h, phase.perUserLimit())), Long.toString(phase.id()),
                Integer.toString(phase.perUserLimit()), Long.toString(quotaUntilMs));
        return new Reservation(Outcome.valueOf((String) r.get(0)), (String) r.get(1));
    }

    /**
     * Bộ đếm quota hết hạn theo giờ đóng tại lúc người mua giữ vé. Đợt được kéo dài nhiều hơn {@link #KEEP_AFTER_EXPIRY} thì bộ đếm của người mua sớm
     * biến mất trong lúc đợt còn mở, và thiếu key được coi là 0. Từ lúc đó phải hỏi thêm Postgres ({@link QuotaCounter#wouldExceed}).
     */
    static boolean quotaMayBeForgotten(SalePhase phase, Duration holdTtl, Instant now) {
        return phase.earliestEnd() != null && !now.isBefore(quotaUntil(phase.earliestEnd(), holdTtl));
    }

    /** Hold cuối của đợt còn trả được quota. */
    private static Instant quotaUntil(Instant phaseEnd, Duration holdTtl) {
        return phaseEnd.plus(holdTtl).plus(KEEP_AFTER_EXPIRY);
    }

    /** @param type RELEASED hoặc EXPIRED */
    EndOutcome end(Hold h, HoldEvent.Type type, boolean byUser) {
        long ga = h.items().getFirst().gaInventoryId();
        return EndOutcome.valueOf(redis.execute(END, List.of(stockKey(ga), holdKey(h.id()), EVENTS, quotaKey(h.salePhaseId(), h.userId())),
                type.name(), Long.toString(h.performanceId()), json.writeValueAsString(HoldEvent.of(type, h)),
                byUser ? "1" : "0"));
    }

    /** @return false nếu vé này đã về kho rồi */
    boolean returnTicket(Hold h, UUID ticketId) {
        long ga = h.items().getFirst().gaInventoryId();
        return redis.execute(RETURN, List.of(stockKey(ga), returnedKey(ticketId), EVENTS, quotaKey(h.salePhaseId(), h.userId())), Long.toString(ga),
                Long.toString(KEEP_RETURNED.toMillis()), Long.toString(h.performanceId()), json.writeValueAsString(HoldEvent.returned(h, ticketId))) == 1;
    }

    /** @param orderId null trừ khi {@code outcome} là OK */
    record CheckoutMark(EndOutcome outcome, UUID orderId) {
    }

    CheckoutMark beginCheckout(UUID holdId, UUID proposedOrderId, Instant now) {
        String order = redis.execute(CHECKOUT, List.of(holdKey(holdId)), proposedOrderId.toString(),
                Long.toString(now.toEpochMilli()));
        return switch (order) {
            case "" -> new CheckoutMark(EndOutcome.MISSING, null);
            case "-" -> new CheckoutMark(EndOutcome.NOT_ACTIVE, null);
            default -> new CheckoutMark(EndOutcome.OK, UUID.fromString(order));
        };
    }

    ConvertOutcome convert(Hold h) {
        return ConvertOutcome.valueOf(redis.execute(CONVERT,
                List.of(stockKey(h.items().getFirst().gaInventoryId()), holdKey(h.id()), EVENTS),
                Long.toString(h.performanceId()), json.writeValueAsString(HoldEvent.of(HoldEvent.Type.CONVERTED, h))));
    }

    record Claim(Outcome outcome, UUID replayedHoldId) {
    }

    /** Chiếm quota cho một hold ghế sắp ghi vào Postgres. OK → phải gọi tiếp {@link #keepClaim} hoặc {@link #dropClaim}. */
    Claim claimSeatQuota(long userId, String idempotencyKey, UUID holdId, int quantity, SalePhase phase, Duration holdTtl) {
        long quotaUntilMs = quotaUntil(phase.endsAt(), holdTtl).toEpochMilli();
        String r = redis.execute(CLAIM, List.of(quotaKey(phase.id(), userId), replayKey(userId, idempotencyKey)),
                Integer.toString(quantity), Integer.toString(phase.perUserLimit()), Long.toString(quotaUntilMs),
                holdId.toString(), Long.toString(CLAIM_TTL.toMillis()));
        return switch (r) {
            case "" -> new Claim(Outcome.OK, null);
            case "-" -> new Claim(Outcome.LIMIT_EXCEEDED, null);
            default -> new Claim(Outcome.REPLAY, UUID.fromString(r));
        };
    }

    void keepClaim(long userId, String idempotencyKey, Duration holdTtl) {
        redis.expire(replayKey(userId, idempotencyKey), holdTtl.plus(KEEP_AFTER_EXPIRY));
    }

    void dropClaim(Quota quota, String idempotencyKey, UUID holdId) {
        redis.execute(UNCLAIM, List.of(quotaKey(quota.salePhaseId(), quota.userId()), replayKey(quota.userId(), idempotencyKey)),
                Integer.toString(quota.quantity()), holdId.toString());
    }

    void giveBackQuota(Quota quota) {
        redis.execute(UNCLAIM, List.of(quotaKey(quota.salePhaseId(), quota.userId())), Integer.toString(quota.quantity()), "");
    }

    void settle(long gaInventoryId, List<HoldEvent> events) {
        List<String> keys = new ArrayList<>(List.of(stockKey(gaInventoryId)));
        events.forEach(e -> keys.add(e.ticketId() == null ? holdKey(e.holdId()) : returnedKey(e.ticketId())));
        redis.execute(SETTLE, keys, Stream.concat(events.stream().map(e -> e.type().name()), Stream.of(Long.toString(KEEP_AFTER_SETTLED.toMillis()))).toArray());
    }

    void reject(HoldEvent e, boolean returnStock, boolean returnQuota) {
        redis.execute(REJECT, List.of(stockKey(e.gaInventoryId()), holdKey(e.holdId()), quotaKey(e.salePhaseId(), e.userId())),
                returnStock ? "1" : "0", returnQuota ? "1" : "0");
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

    /** Gửi một mốc đi cùng đường với các event kho. */
    void checkpoint(long gaInventoryId, Level level) {
        redis.opsForStream().add(EVENTS, Map.of("key", Long.toString(level.performanceId()),
                "event", json.writeValueAsString(HoldEvent.checkpoint(gaInventoryId, level.performanceId(), level.version()))));
    }

    void nothingInFlight(long gaInventoryId, long expectedVersion) {
        redis.execute(NOTHING_IN_FLIGHT, List.of(stockKey(gaInventoryId)), Long.toString(expectedVersion));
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

    Optional<UUID> findReplay(long userId, String idempotencyKey) {
        return Optional.ofNullable(redis.opsForValue().get(replayKey(userId, idempotencyKey))).map(UUID::fromString);
    }

    Optional<Hold> findHold(UUID id) {
        Map<String, String> m = redis.<String, String>opsForHash().entries(holdKey(id));
        return m.isEmpty() ? Optional.empty() : Optional.of(new Hold(id, Long.parseLong(m.get("perf")),
                Long.parseLong(m.get("user")), m.get("phase") == null ? null : Long.valueOf(m.get("phase")),
                Hold.Status.valueOf(m.get("status")), m.get("key"),
                Instant.ofEpochMilli(Long.parseLong(m.get("expires"))), Instant.ofEpochMilli(Long.parseLong(m.get("created"))),
                List.of(new Hold.Item(null, Long.valueOf(m.get("ga")), Integer.parseInt(m.get("qty")), null))));
    }

    private static String stockKey(long gaInventoryId) {
        return "ga:" + gaInventoryId;
    }

    private static String replayKey(long userId, String idempotencyKey) {
        return "idem:" + userId + ":" + idempotencyKey;
    }

    /** @param salePhaseId null (hold cũ) → key không bao giờ tồn tại */
    static String quotaKey(Long salePhaseId, long userId) {
        return "quota:" + salePhaseId + ":" + userId;
    }

    private static String returnedKey(UUID ticketId) {
        return "returned:" + ticketId;
    }

    private static String holdKey(UUID id) {
        return "hold:" + id;
    }
}
