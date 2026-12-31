package com.ticketing.identity.internal;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;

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

import com.ticketing.shared.BusinessException;

@RestController
class AuthController {

    record Credentials(String email, String password) {
        @Override
        public String toString() {
            return "Credentials[" + email + "]"; // không để mật khẩu lọt vào log
        }
    }

    /** @param emailVerified chưa thì gọi {@code verify-email} rồi dùng token mới: token này không giữ được vé */
    record Session(long userId, String accessToken, Instant expiresAt, boolean emailVerified) {
    }

    record CodeRequest(String code) {
    }

    private record Account(long id, String passwordHash, String role, boolean verified) {
    }

    private final JdbcClient jdbc;
    private final Tokens tokens;
    private final EmailVerification verification;
    private final IdentityProperties props;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final String unknownUserHash = passwords.encode("no such user");

    AuthController(JdbcClient jdbc, Tokens tokens, EmailVerification verification, IdentityProperties props, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.verification = verification;
        this.props = props;
        this.tx = tx;
    }

    @PostMapping("/api/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    Session register(@RequestBody Credentials req) {
        String email = email(req);
        int bytes = req.password() == null ? 0 : req.password().getBytes(StandardCharsets.UTF_8).length;
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || email.length() > 254) {
            throw BusinessException.invalid("email is not valid");
        }
        if (bytes < 8 || bytes > 72) { // bcrypt chỉ dùng 72 byte đầu
            throw BusinessException.invalid("password must have 8 to 72 bytes");
        }
        try {
            String hash = passwords.encode(req.password()); // chậm có chủ ý, nên ở ngoài transaction
            long created = tx.execute(status -> {
                dropAbandoned(email);
                long id = jdbc.sql("INSERT INTO user_account (email, password_hash) VALUES (?, ?) RETURNING id").params(email, hash).query(Long.class).single();
                verification.sendCode(id);
                return id;
            });
            return session(created, "USER", false);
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
        return session(userId, jdbc.sql("SELECT role FROM user_account WHERE id = ?").param(userId).query(String.class).single(), true);
    }

    @PostMapping("/api/auth/login")
    Session login(@RequestBody Credentials req) {
        var account = jdbc.sql("SELECT id, password_hash, role, email_verified_at IS NOT NULL FROM user_account WHERE email = ?").param(email(req))
                .query((rs, i) -> new Account(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4))).optional();
        // Email không tồn tại vẫn tốn thời gian như thật, để không dò được email nào có tài khoản.
        String password = req.password() == null || req.password().getBytes(StandardCharsets.UTF_8).length > 72 ? "" : req.password();
        boolean matches = passwords.matches(password, account.map(Account::passwordHash).orElse(unknownUserHash));
        if (account.isEmpty() || !matches) {
            throw BusinessException.unauthenticated("Wrong email or password");
        }
        return session(account.get().id(), account.get().role(), account.get().verified());
    }

    private static String email(Credentials req) {
        return req.email() == null ? "" : req.email().strip().toLowerCase(Locale.ROOT);
    }

    private Session session(long userId, String role, boolean verified) {
        var token = tokens.issue(new Tokens.Identity(userId, role, verified));
        return new Session(userId, token.accessToken(), token.expiresAt(), verified);
    }
}
