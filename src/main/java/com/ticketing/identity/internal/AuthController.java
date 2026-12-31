package com.ticketing.identity.internal;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Locale;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.PasswordChanged;
import com.ticketing.identity.internal.AccountSessions.Session;
import com.ticketing.shared.BusinessException;

@RestController
class AuthController {

    record Credentials(String email, String password) {
        @Override
        public String toString() {
            return "Credentials[" + email + "]"; // không để mật khẩu lọt vào log
        }
    }

    record CodeRequest(String code) {
    }

    record EmailRequest(String email) {
    }

    record ResetRequest(String email, String code, String password) {
        @Override
        public String toString() {
            return "ResetRequest[" + email + "]";
        }
    }

    record ChangeRequest(String currentPassword, String newPassword) {
        @Override
        public String toString() {
            return "ChangeRequest[]";
        }
    }

    private record Account(long id, String passwordHash) {
    }

    private final JdbcClient jdbc;
    private final AccountSessions sessions;
    private final EndedSessionCache ended;
    private final EmailVerification verification;
    private final PasswordReset resets;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final IdentityProperties props;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final String unknownUserHash = passwords.encode("no such user");

    AuthController(JdbcClient jdbc, AccountSessions sessions, EndedSessionCache ended, EmailVerification verification, PasswordReset resets,
            ApplicationEventPublisher events, Clock clock, IdentityProperties props, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.ended = ended;
        this.verification = verification;
        this.resets = resets;
        this.events = events;
        this.clock = clock;
        this.props = props;
        this.tx = tx;
    }

    @PostMapping("/api/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    Session register(@RequestBody Credentials req) {
        String email = email(req.email());
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || email.length() > 254) {
            throw BusinessException.invalid("email is not valid");
        }
        String hash = hash(req.password());
        try {
            long created = tx.execute(status -> {
                dropAbandoned(email);
                long id = jdbc.sql("INSERT INTO user_account (email, password_hash) VALUES (?, ?) RETURNING id").params(email, hash).query(Long.class).single();
                verification.sendCode(id);
                return id;
            });
            return sessions.open(created);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(HttpStatus.CONFLICT, "email-taken", "This email already has an account");
        }
    }

    /**
     * Đăng ký bằng email của người khác thì không bao giờ xác minh được; đừng để việc đó chặn chủ thật của email. Tài khoản như vậy chưa lấy được vé nào, trừ ở chế độ dev,
     * nên ở đó không xoá.
     */
    private void dropAbandoned(String email) {
        if (!props.trustUserHeader()) {
            jdbc.sql("""
                    DELETE FROM user_account u WHERE email = ? AND email_verified_at IS NULL AND role = 'USER'
                    AND NOT EXISTS (SELECT 1 FROM email_verification v WHERE v.user_id = u.id AND v.expires_at > now())""").param(email).update();
        }
    }

    /** Gửi lại mã. */
    @PostMapping("/api/auth/email-code")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void sendCode(@RequestHeader("X-User-Id") long userId) {
        verification.sendCode(userId);
    }

    /** @return phiên mới, giữ được vé */
    @PostMapping("/api/auth/verify-email")
    Session verifyEmail(@RequestHeader("X-User-Id") long userId, @RequestBody CodeRequest req) {
        if (req.code() == null) {
            throw BusinessException.invalid("code is required");
        }
        verification.verify(userId, req.code());
        return sessions.open(userId);
    }

    @PostMapping("/api/auth/login")
    Session login(@RequestBody Credentials req) {
        var account = jdbc.sql("SELECT id, password_hash FROM user_account WHERE email = ?").param(email(req.email()))
                .query((rs, i) -> new Account(rs.getLong(1), rs.getString(2))).optional();
        // Email không tồn tại vẫn tốn thời gian như thật, để không dò được email nào có tài khoản.
        boolean matches = matches(req.password(), account.map(Account::passwordHash).orElse(unknownUserHash));
        if (account.isEmpty() || !matches) {
            throw BusinessException.unauthenticated("Wrong email or password");
        }
        return sessions.open(account.get().id());
    }

    // ---------- mật khẩu ----------

    /** Luôn 204: không cho biết email này có tài khoản hay không. */
    @PostMapping("/api/auth/forgot-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void forgotPassword(@RequestBody EmailRequest req) {
        tx.executeWithoutResult(status -> jdbc.sql("SELECT id FROM user_account WHERE email = ?").param(email(req.email())).query(Long.class).optional()
                .ifPresent(resets::request));
    }

    /** Mã đến từ hộp thư, nên ai dùng được nó cũng là chủ của email: tài khoản được xác minh luôn. */
    @PostMapping("/api/auth/reset-password")
    Session resetPassword(@RequestBody ResetRequest req) {
        String hash = hash(req.password());
        long userId = tx.execute(status -> {
            long id = resets.use(email(req.email()), req.code() == null ? "" : req.code())
                    .orElseThrow(() -> new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "wrong-code", "Wrong or expired code"));
            jdbc.sql("UPDATE user_account SET email_verified_at = coalesce(email_verified_at, ?) WHERE id = ?").params(Timestamp.from(clock.instant()), id).update();
            setPassword(id, hash);
            return id;
        });
        ended.refresh();
        return sessions.open(userId);
    }

    /** @return phiên mới; mọi phiên cũ, kể cả phiên đang dùng, đã kết thúc */
    @PostMapping("/api/auth/change-password")
    Session changePassword(@RequestHeader("X-User-Id") long userId, @RequestBody ChangeRequest req) {
        String current = jdbc.sql("SELECT password_hash FROM user_account WHERE id = ?").param(userId).query(String.class).optional()
                .orElseThrow(() -> BusinessException.unauthenticated("This account does not exist"));
        if (!matches(req.currentPassword(), current)) {
            throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "wrong-password", "The current password is wrong");
        }
        String hash = hash(req.newPassword());
        tx.executeWithoutResult(status -> setPassword(userId, hash));
        ended.refresh();
        return sessions.open(userId);
    }

    /** Mất máy, hay quên đăng xuất ở máy người khác. */
    @PostMapping("/api/auth/logout-everywhere")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logoutEverywhere(@RequestHeader("X-User-Id") long userId) {
        sessions.end(userId);
        ended.refresh();
    }

    private void setPassword(long userId, String hash) {
        jdbc.sql("UPDATE user_account SET password_hash = ? WHERE id = ?").params(hash, userId).update();
        sessions.end(userId);
        events.publishEvent(new PasswordChanged(userId, clock.instant()));
    }

    /** Chậm có chủ ý, nên gọi ngoài transaction. */
    private String hash(String password) {
        int bytes = password == null ? 0 : password.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < 8 || bytes > 72) { // bcrypt chỉ dùng 72 byte đầu
            throw BusinessException.invalid("password must have 8 to 72 bytes");
        }
        return passwords.encode(password);
    }

    private boolean matches(String password, String hash) {
        return passwords.matches(password == null || password.getBytes(StandardCharsets.UTF_8).length > 72 ? "" : password, hash);
    }

    private static String email(String given) {
        return given == null ? "" : given.strip().toLowerCase(Locale.ROOT);
    }
}
