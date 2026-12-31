package com.ticketing.identity.internal;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.ticketing.identity.PasswordResetRequested;

/**
 * Mã đặt lại mật khẩu (ADR-0015 mục 8). Khác mã xác minh email: ai cũng xin được mã cho tài khoản của người khác, và đoán trúng là chiếm được tài khoản. Vì vậy mã dài (50 bit)
 * chứ không dựa vào số lần đoán, và xin lại thì gửi lại đúng mã cũ: kẻ phá không làm hỏng được mã chủ thật đang cầm.
 */
@Component
class PasswordReset {

    private static final Duration CODE_TTL = Duration.ofMinutes(30);
    private static final Duration BETWEEN_MAILS = Duration.ofMinutes(1);
    /** Không có 0/O, 1/I: người ta có thể phải gõ tay. */
    private static final String LETTERS = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final int LENGTH = 10;

    private final SecureRandom random = new SecureRandom();
    private final JdbcClient jdbc;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    PasswordReset(JdbcClient jdbc, ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
    }

    /** Trong transaction. Vừa gửi xong thì không gửi nữa, và không nói ra: câu trả lời không được cho biết email này có tài khoản hay không. */
    void request(long userId) {
        Instant now = clock.instant();
        record Sent(String code, Instant expiresAt) {
        }
        jdbc.sql("""
                INSERT INTO password_reset AS r (user_id, code, sent_at, expires_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET sent_at = excluded.sent_at,
                    code = CASE WHEN r.expires_at > excluded.sent_at THEN r.code ELSE excluded.code END,
                    expires_at = CASE WHEN r.expires_at > excluded.sent_at THEN r.expires_at ELSE excluded.expires_at END
                WHERE r.sent_at <= ? RETURNING code, expires_at""")
                .params(userId, newCode(), Timestamp.from(now), Timestamp.from(now.plus(CODE_TTL)), Timestamp.from(now.minus(BETWEEN_MAILS)))
                .query((rs, i) -> new Sent(rs.getString(1), rs.getTimestamp(2).toInstant())).optional()
                .ifPresent(s -> events.publishEvent(new PasswordResetRequested(userId, s.code(), now, s.expiresAt())));
    }

    /** Trong transaction. Mỗi mã dùng một lần. @return tài khoản của mã này */
    Optional<Long> use(String email, String code) {
        return jdbc.sql("""
                DELETE FROM password_reset r USING user_account u WHERE u.id = r.user_id AND u.email = ? AND r.code = ? AND r.expires_at > ? RETURNING u.id""")
                .params(email, code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT), Timestamp.from(clock.instant())).query(Long.class).optional();
    }

    private String newCode() {
        return random.ints(LENGTH, 0, LETTERS.length()).collect(StringBuilder::new, (s, i) -> s.append(LETTERS.charAt(i)), StringBuilder::append).toString();
    }
}
