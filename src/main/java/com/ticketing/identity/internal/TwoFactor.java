package com.ticketing.identity.internal;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.net.URLEncoder;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.encrypt.AesBytesEncryptor;
import org.springframework.security.crypto.encrypt.AesBytesEncryptor.CipherAlgorithm;
import org.springframework.security.crypto.encrypt.BytesEncryptor;
import org.springframework.security.crypto.keygen.KeyGenerators;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.identity.TwoFactorChanged;
import com.ticketing.identity.TwoFactorChanged.What;
import com.ticketing.shared.BusinessException;

/** Lớp thứ hai khi đăng nhập: mã từ ứng dụng xác thực, hoặc một mã dự phòng (ADR-0032). */
@Component
class TwoFactor {

    static final int MAX_ATTEMPTS = 5;
    private static final Duration ATTEMPTS_WINDOW = Duration.ofMinutes(15);
    private static final Duration SETUP_TTL = Duration.ofMinutes(10);
    private static final int RECOVERY_CODES = 10;
    /** Không có 0/O, 1/I: người ta chép ra giấy. */
    private static final String LETTERS = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final Logger log = LoggerFactory.getLogger(TwoFactor.class);

    /** @param secret để gõ tay; {@code uri} là thứ nằm trong mã QR */
    record Setup(String secret, String uri) {
    }

    private record Secrets(byte[] current, byte[] pending, Instant pendingUntil, int attempts) {
    }

    private final SecureRandom random = new SecureRandom();
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final SecretKey hashKey;
    private final BytesEncryptor encryptor;

    TwoFactor(IdentityProperties props, JdbcClient jdbc, TransactionTemplate tx, ApplicationEventPublisher events, Clock clock) {
        if (props.twoFactorKey().getBytes(UTF_8).length < 32) {
            throw new IllegalStateException("ticketing.identity.two-factor-key needs at least 32 bytes");
        }
        this.jdbc = jdbc;
        this.tx = tx;
        this.events = events;
        this.clock = clock;
        this.hashKey = derive(props.twoFactorKey(), "recovery-code");
        this.encryptor = new AesBytesEncryptor(derive(props.twoFactorKey(), "totp-secret"), KeyGenerators.secureRandom(16), CipherAlgorithm.GCM);
    }

    boolean on(long userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM two_factor WHERE user_id = ? AND secret IS NOT NULL)").param(userId).query(Boolean.class).single();
    }

    // ---------- kiểm tra ----------

    /**
     * Gọi ngoài transaction: lần đoán sai phải được đếm dù việc phía sau hỏng. Người gọi đã xác thực bằng mật khẩu hoặc phiên còn sống.
     *
     * @param code 6 số từ ứng dụng, hoặc một mã dự phòng
     */
    void check(long userId, String code) {
        String typed = code == null ? "" : code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        if (typed.isEmpty()) {
            throw codeRequired();
        }
        Secrets s = countAttempt(userId).orElseThrow(this::blocked);
        if (typed.matches("[0-9]{6}")) {
            var step = Totp.match(open(s.current()), typed, clock.instant());
            if (step.isPresent()) {
                if (jdbc.sql("UPDATE two_factor SET last_step = ?, attempts = 0 WHERE user_id = ? AND last_step < ?")
                        .params(step.getAsLong(), userId, step.getAsLong()).update() == 0) {
                    throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "code-already-used", "Each code works once, wait for the next one");
                }
                return;
            }
        } else if (useRecoveryCode(userId, typed)) {
            return;
        }
        if (s.attempts() == MAX_ATTEMPTS) {
            log.warn("Too many wrong two-factor codes for account {}", userId);
            tx.executeWithoutResult(status -> publish(userId, What.BLOCKED, 0));
        }
        throw wrong();
    }

    static BusinessException codeRequired() {
        return new BusinessException(HttpStatus.FORBIDDEN, "two-factor-code-required", "Sign in with a code from your authenticator app");
    }

    private static BusinessException wrong() {
        return new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "wrong-code", "Wrong code");
    }

    private BusinessException blocked() {
        return new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "two-factor-blocked", "Too many wrong codes, try again later",
                Map.of("retryAfterSeconds", ATTEMPTS_WINDOW.toSeconds()));
    }

    /** Đếm trước rồi mới so, trong một câu: gửi song song nghìn lần đoán cũng chỉ có 5 lần được so. @return rỗng nếu đã hết lượt */
    private Optional<Secrets> countAttempt(long userId) {
        Timestamp now = Timestamp.from(clock.instant());
        Timestamp oldWindow = Timestamp.from(clock.instant().minus(ATTEMPTS_WINDOW));
        return jdbc.sql("""
                UPDATE two_factor SET attempts = CASE WHEN attempts_since <= ? OR attempts = 0 THEN 1 ELSE attempts + 1 END,
                    attempts_since = CASE WHEN attempts_since <= ? OR attempts = 0 THEN ? ELSE attempts_since END
                WHERE user_id = ? AND (attempts < ? OR attempts_since <= ?) RETURNING secret, pending_secret, pending_until, attempts""")
                .params(oldWindow, oldWindow, now, userId, MAX_ATTEMPTS, oldWindow)
                .query((rs, i) -> new Secrets(rs.getBytes(1), rs.getBytes(2), rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant(), rs.getInt(4)))
                .optional();
    }

    private boolean useRecoveryCode(long userId, String typed) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (jdbc.sql("DELETE FROM recovery_code WHERE user_id = ? AND hash = ?").params(userId, hash(typed)).update() == 0) {
                return false;
            }
            jdbc.sql("UPDATE two_factor SET attempts = 0 WHERE user_id = ?").param(userId).update();
            publish(userId, What.RECOVERY_CODE_USED, jdbc.sql("SELECT count(*) FROM recovery_code WHERE user_id = ?").param(userId).query(Integer.class).single());
            return true;
        }));
    }

    // ---------- bật, đổi máy, tắt ----------

    /** Khoá đang dùng vẫn dùng được tới khi {@link #turnOn} xác nhận khoá mới. */
    Setup begin(long userId, String email) {
        byte[] secret = new byte[20];
        random.nextBytes(secret);
        Instant now = clock.instant();
        jdbc.sql("""
                INSERT INTO two_factor (user_id, pending_secret, pending_until, attempts_since) VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET pending_secret = excluded.pending_secret, pending_until = excluded.pending_until""")
                .params(userId, encryptor.encrypt(secret), Timestamp.from(now.plus(SETUP_TTL)), Timestamp.from(now)).update();
        String typed = Totp.base32(secret);
        return new Setup(typed, "otpauth://totp/Ticketing:" + URLEncoder.encode(email, UTF_8).replace("+", "%20") + "?secret=" + typed + "&issuer=Ticketing");
    }

    /**
     * Gọi ngoài transaction, như {@link #check}.
     *
     * @param andThen chạy trong cùng transaction với việc bật
     * @return các mã dự phòng, chỉ đọc được lần này
     */
    List<String> turnOn(long userId, String code, Runnable andThen) {
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM two_factor WHERE user_id = ? AND pending_until > ?)").params(userId, Timestamp.from(clock.instant())).query(Boolean.class).single()) {
            throw setupExpired();
        }
        Secrets s = countAttempt(userId).orElseThrow(this::blocked);
        if (s.pending() == null) {
            throw setupExpired();
        }
        long step = Totp.match(open(s.pending()), code == null ? "" : code.replaceAll("\\s", ""), clock.instant()).orElseThrow(TwoFactor::wrong);
        List<String> codes = new ArrayList<>();
        while (codes.size() < RECOVERY_CODES) {
            codes.add(random.ints(10, 0, LETTERS.length()).collect(StringBuilder::new, (b, i) -> b.append(LETTERS.charAt(i)), StringBuilder::append).toString());
        }
        tx.executeWithoutResult(status -> {
            // So lại khoá: hai cửa sổ cùng cài thì chỉ một bên thắng, và bên thua biết mình thua
            if (jdbc.sql("""
                    UPDATE two_factor SET secret = pending_secret, pending_secret = NULL, pending_until = NULL, last_step = ?, attempts = 0
                    WHERE user_id = ? AND pending_secret = ?""").params(step, userId, s.pending()).update() == 0) {
                throw setupExpired();
            }
            jdbc.sql("DELETE FROM recovery_code WHERE user_id = ?").param(userId).update();
            codes.forEach(c -> jdbc.sql("INSERT INTO recovery_code (user_id, hash) VALUES (?, ?)").params(userId, hash(c)).update());
            publish(userId, What.TURNED_ON, 0);
            andThen.run();
        });
        return codes.stream().map(c -> c.substring(0, 5) + "-" + c.substring(5)).toList();
    }

    private static BusinessException setupExpired() {
        return new BusinessException(HttpStatus.GONE, "two-factor-setup-expired", "Start the setup again");
    }

    /** Trong transaction. Idempotent. */
    void turnOff(long userId, What why) {
        if (jdbc.sql("DELETE FROM two_factor WHERE user_id = ?").param(userId).update() == 1) {
            publish(userId, why, 0);
        }
    }

    private void publish(long userId, What what, int codesLeft) {
        events.publishEvent(new TwoFactorChanged(userId, what, codesLeft, clock.instant()));
    }

    // ---------- khoá ----------

    private byte[] open(byte[] encrypted) {
        try {
            return encryptor.decrypt(encrypted);
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new IllegalStateException("Cannot read a two-factor secret: was ticketing.identity.two-factor-key changed?", e);
        }
    }

    private byte[] hash(String recoveryCode) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(hashKey);
            return mac.doFinal(recoveryCode.getBytes(UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SecretKey derive(String key, String purpose) {
        try {
            return new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest((purpose + ":" + key).getBytes(UTF_8)), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
