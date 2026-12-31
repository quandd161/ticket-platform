package com.ticketing.identity.internal;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.ticketing.identity.EmailCodeIssued;
import com.ticketing.shared.BusinessException;

/** Mã 6 chữ số gửi qua email (ADR-0015 mục 6). Đoán được 5 lần mỗi mã, mỗi phút xin được một mã: dò hết một nửa số mã mất hơn hai tháng. */
@Component
class EmailVerification {

    static final Duration CODE_TTL = Duration.ofMinutes(15);
    private static final Duration BETWEEN_CODES = Duration.ofMinutes(1);
    private static final int MAX_ATTEMPTS = 5;

    private final SecureRandom random = new SecureRandom();
    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    EmailVerification(JdbcClient jdbc, ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
    }

    /** Thay mã cũ nếu có. Đã xác minh rồi thì không gửi gì. */
    @Transactional
    public void sendCode(long userId) {
        if (verified(userId)) {
            return;
        }
        Instant now = clock.instant();
        String code = "%06d".formatted(random.nextInt(1_000_000));
        int written = jdbc.sql("""
                INSERT INTO email_verification (user_id, code, sent_at, expires_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET code = EXCLUDED.code, attempts = 0, sent_at = EXCLUDED.sent_at, expires_at = EXCLUDED.expires_at
                WHERE email_verification.sent_at <= ?""")
                .params(userId, code, Timestamp.from(now), Timestamp.from(now.plus(CODE_TTL)), Timestamp.from(now.minus(BETWEEN_CODES))).update();
        if (written == 0) {
            throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "code-just-sent", "A code was sent less than a minute ago, check your mail first",
                    Map.of("retryAfterSeconds", BETWEEN_CODES.toSeconds()));
        }
        events.publishEvent(new EmailCodeIssued(userId, code, now, now.plus(CODE_TTL)));
    }

    /** Idempotent. */
    void verify(long userId, String code) {
        if (verified(userId)) {
            return;
        }
        // Đếm trước rồi mới so, trong một câu: gửi song song nghìn lần đoán cũng chỉ có 5 lần được so
        var expected = jdbc.sql("""
                UPDATE email_verification SET attempts = attempts + 1 WHERE user_id = ? AND attempts < ? AND expires_at > ? RETURNING code""")
                .params(userId, MAX_ATTEMPTS, Timestamp.from(clock.instant())).query(String.class).optional();
        if (expected.isEmpty()) {
            throw new BusinessException(HttpStatus.GONE, "code-expired", "This code can no longer be used, ask for a new one");
        }
        if (!expected.get().equals(code.strip())) {
            throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "wrong-code", "Wrong code");
        }
        jdbc.sql("UPDATE user_account SET email_verified_at = ? WHERE id = ? AND email_verified_at IS NULL").params(Timestamp.from(clock.instant()), userId).update();
        jdbc.sql("DELETE FROM email_verification WHERE user_id = ?").param(userId).update();
    }

    private boolean verified(long userId) {
        return jdbc.sql("SELECT email_verified_at IS NOT NULL FROM user_account WHERE id = ?").param(userId).query(Boolean.class).optional()
                .orElseThrow(() -> BusinessException.unauthenticated("This account does not exist"));
    }
}
