package com.ticketing.identity.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import com.ticketing.identity.internal.RateLimitProperties.Rule;
import com.ticketing.identity.internal.RateLimitProperties.Subject;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Token bucket ở Redis, nên giới hạn tính chung cho mọi instance. Redis lỗi thì cho qua: rate limit là lớp giảm tải, giới hạn vé mỗi
 * user mới là luật bán hàng và không phụ thuộc vào đây.
 * <p>
 * IP là địa chỉ của kết nối. Chạy sau reverse proxy thì phải bật {@code server.forward-headers-strategy}, nếu không mọi người
 * dùng chung một giới hạn; chỉ bật khi proxy ghi đè header đó, vì client tự gửi được.
 */
@Component
class RateLimiter implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
    /** Redis lỗi thì bỏ qua kiểm tra chừng này, để request không phải lần lượt chờ timeout. */
    private static final long BYPASS_NANOS = 1_000_000_000L;

    /**
     * Chỉ trừ khi mọi bucket đều còn, để request bị luật này chặn không ăn vào giới hạn của luật kia. Trả về 0 nếu cho qua, ngược
     * lại là số ms phải chờ. ARGV theo cặp (burst, perSecond) của từng key.
     */
    private static final RedisScript<Long> TAKE = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1] * 1000 + math.floor(t[2] / 1000)
            local left, wait = {}, 0
            for i, key in ipairs(KEYS) do
                local burst, rate = tonumber(ARGV[2 * i - 1]), tonumber(ARGV[2 * i])
                local b = redis.call('HMGET', key, 'tokens', 'at')
                left[i] = b[1] and math.min(burst, tonumber(b[1]) + math.max(0, now - tonumber(b[2])) * rate / 1000) or burst
                if left[i] < 1 then wait = math.max(wait, math.ceil((1 - left[i]) * 1000 / rate)) end
            end
            if wait > 0 then return wait end
            for i, key in ipairs(KEYS) do
                redis.call('HSET', key, 'tokens', tostring(left[i] - 1), 'at', now)
                redis.call('PEXPIRE', key, math.ceil(tonumber(ARGV[2 * i - 1]) * 1000 / tonumber(ARGV[2 * i])) + 1000)
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final Map<String, List<Rule>> rules;
    private volatile long bypassUntil = System.nanoTime();

    RateLimiter(StringRedisTemplate redis, RateLimitProperties props, MeterRegistry meters) {
        this.redis = redis;
        this.meters = meters;
        this.rules = props.enabled() ? props.rules().stream().collect(Collectors.groupingBy(Rule::endpoint)) : Map.of();
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String endpoint = request.getMethod() + " " + request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        List<Rule> applicable = rules.get(endpoint);
        if (applicable == null || System.nanoTime() - bypassUntil < 0) {
            return true;
        }
        List<String> keys = new ArrayList<>();
        List<String> args = new ArrayList<>();
        for (Rule rule : applicable) {
            String who = rule.by() == Subject.IP ? request.getRemoteAddr() : request.getHeader(IdentityFilter.USER_HEADER);
            if (who != null) {
                keys.add("rl:" + rule.by() + ":" + who + ":" + endpoint);
                args.add(Integer.toString(rule.burst()));
                args.add(Double.toString(rule.perSecond()));
            }
        }
        long waitMs = keys.isEmpty() ? 0 : take(keys, args);
        if (waitMs > 0) {
            meters.counter("ticketing.rate-limit.rejected", "endpoint", endpoint).increment();
            response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(Math.ceilDiv(waitMs, 1000)));
            throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "rate-limited", "Too many requests, slow down");
        }
        return true;
    }

    private long take(List<String> keys, List<String> args) {
        try {
            return redis.execute(TAKE, keys, args.toArray());
        } catch (RuntimeException e) {
            bypassUntil = System.nanoTime() + BYPASS_NANOS;
            log.warn("Rate limiting is off for a moment: {}", e.toString());
            meters.counter("ticketing.rate-limit.errors").increment();
            return 0;
        }
    }
}
