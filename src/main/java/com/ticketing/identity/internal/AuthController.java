package com.ticketing.identity.internal;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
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

    record Session(long userId, String accessToken, Instant expiresAt) {
    }

    private record Account(long id, String passwordHash, String role) {
    }

    private final JdbcClient jdbc;
    private final Tokens tokens;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final String unknownUserHash = passwords.encode("no such user");

    AuthController(JdbcClient jdbc, Tokens tokens) {
        this.jdbc = jdbc;
        this.tokens = tokens;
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
            long id = jdbc.sql("INSERT INTO user_account (email, password_hash) VALUES (?, ?) RETURNING id")
                    .params(email, passwords.encode(req.password())).query(Long.class).single();
            return session(id, "USER");
        } catch (DuplicateKeyException e) {
            throw new BusinessException(HttpStatus.CONFLICT, "email-taken", "This email already has an account");
        }
    }

    @PostMapping("/api/auth/login")
    Session login(@RequestBody Credentials req) {
        var account = jdbc.sql("SELECT id, password_hash, role FROM user_account WHERE email = ?").param(email(req))
                .query((rs, i) -> new Account(rs.getLong(1), rs.getString(2), rs.getString(3))).optional();
        // Email không tồn tại vẫn tốn thời gian như thật, để không dò được email nào có tài khoản.
        String password = req.password() == null || req.password().getBytes(StandardCharsets.UTF_8).length > 72 ? "" : req.password();
        boolean matches = passwords.matches(password, account.map(Account::passwordHash).orElse(unknownUserHash));
        if (account.isEmpty() || !matches) {
            throw BusinessException.unauthenticated("Wrong email or password");
        }
        return session(account.get().id(), account.get().role());
    }

    private static String email(Credentials req) {
        return req.email() == null ? "" : req.email().strip().toLowerCase(Locale.ROOT);
    }

    private Session session(long userId, String role) {
        var token = tokens.issue(new Tokens.Identity(userId, role));
        return new Session(userId, token.accessToken(), token.expiresAt());
    }
}
