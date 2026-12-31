package com.ticketing.identity.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Locale;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.PasswordChanged;
import com.ticketing.identity.internal.AccountSessions.Session;
import com.ticketing.shared.BusinessException;

@RestController
class AuthController {

    /** @param code chỉ khi đăng nhập vào tài khoản đã bật hai lớp */
    record Credentials(String email, String password, String code) {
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
    private final Passwords passwords;
    private final TwoFactor twoFactor;

    AuthController(JdbcClient jdbc, AccountSessions sessions, EndedSessionCache ended, EmailVerification verification, PasswordReset resets,
            ApplicationEventPublisher events, Clock clock, IdentityProperties props, TransactionTemplate tx, Passwords passwords, TwoFactor twoFactor) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.ended = ended;
        this.verification = verification;
        this.resets = resets;
        this.events = events;
        this.clock = clock;
        this.props = props;
        this.tx = tx;
        this.passwords = passwords;
        this.twoFactor = twoFactor;
    }

    @PostMapping("/api/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    Session register(@RequestBody Credentials req) {
        String email = validEmail(req.email());
        String hash = passwords.hash(req.password());
        try {
            long created = tx.execute(status -> {
                dropAbandoned(email);
                long id = jdbc.sql("INSERT INTO user_account (email, password_hash) VALUES (?, ?) RETURNING id").params(email, hash).query(Long.class).single();
                verification.sendCode(id);
                return id;
            });
            return sessions.open(created, false);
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
    Session verifyEmail(@RequestHeader("X-User-Id") long userId, @RequestAttribute(name = IdentityFilter.TWO_FACTOR_ATTRIBUTE, required = false) Boolean twoFactorPassed,
            @RequestBody CodeRequest req) {
        if (req.code() == null) {
            throw BusinessException.invalid("code is required");
        }
        verification.verify(userId, req.code());
        return sessions.open(userId, Boolean.TRUE.equals(twoFactorPassed));
    }

    /** Thiếu mã thì trả 403 {@code two-factor-code-required}: client hỏi mã rồi gửi lại cả ba. */
    @PostMapping("/api/auth/login")
    Session login(@RequestBody Credentials req) {
        var account = jdbc.sql("SELECT id, password_hash FROM user_account WHERE email = ?").param(email(req.email()))
                .query((rs, i) -> new Account(rs.getLong(1), rs.getString(2))).optional();
        if (!passwords.matches(req.password(), account.map(Account::passwordHash).orElse(null))) {
            throw BusinessException.unauthenticated("Wrong email or password");
        }
        long userId = account.orElseThrow().id();
        boolean twoFactorOn = twoFactor.on(userId);
        if (twoFactorOn) {
            twoFactor.check(userId, req.code());
        }
        return sessions.open(userId, twoFactorOn);
    }

    // ---------- mật khẩu ----------

    /** Luôn 204: không cho biết email này có tài khoản hay không. */
    @PostMapping("/api/auth/forgot-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void forgotPassword(@RequestBody EmailRequest req) {
        tx.executeWithoutResult(status -> jdbc.sql("SELECT id FROM user_account WHERE email = ?").param(email(req.email())).query(Long.class).optional()
                .ifPresent(resets::request));
    }

    /**
     * Mã đến từ hộp thư, nên ai dùng được nó cũng là chủ của email: tài khoản được xác minh luôn. Hộp thư không thay được lớp thứ hai: tài khoản đã bật hai lớp thì mật khẩu
     * đổi xong vẫn trả 403 {@code two-factor-code-required}, và phải đăng nhập bằng mật khẩu mới kèm mã.
     */
    @PostMapping("/api/auth/reset-password")
    Session resetPassword(@RequestBody ResetRequest req) {
        String hash = passwords.hash(req.password());
        long userId = tx.execute(status -> {
            long id = resets.use(email(req.email()), req.code() == null ? "" : req.code())
                    .orElseThrow(() -> new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "wrong-code", "Wrong or expired code"));
            jdbc.sql("UPDATE user_account SET email_verified_at = coalesce(email_verified_at, ?) WHERE id = ?").params(Timestamp.from(clock.instant()), id).update();
            setPassword(id, hash);
            return id;
        });
        ended.refresh();
        return sessions.open(userId, false);
    }

    /** @return phiên mới; mọi phiên cũ, kể cả phiên đang dùng, đã kết thúc */
    @PostMapping("/api/auth/change-password")
    Session changePassword(@RequestHeader("X-User-Id") long userId, @RequestAttribute(name = IdentityFilter.TWO_FACTOR_ATTRIBUTE, required = false) Boolean twoFactorPassed,
            @RequestBody ChangeRequest req) {
        passwords.check(userId, req.currentPassword());
        String hash = passwords.hash(req.newPassword());
        Session fresh = tx.execute(status -> {
            setPassword(userId, hash);
            return sessions.open(userId, Boolean.TRUE.equals(twoFactorPassed)); // không mở được phiên thì mật khẩu cũng không đổi
        });
        ended.refresh();
        return fresh;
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

    static String validEmail(String given) {
        String email = email(given);
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || email.length() > 254) {
            throw BusinessException.invalid("email is not valid");
        }
        return email;
    }

    private static String email(String given) {
        return given == null ? "" : given.strip().toLowerCase(Locale.ROOT);
    }
}
