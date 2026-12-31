package com.ticketing.identity.internal;

import java.nio.charset.StandardCharsets;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

import com.ticketing.shared.BusinessException;

/** bcrypt chậm có chủ ý, nên gọi ngoài transaction. */
@Component
class Passwords {

    private final JdbcClient jdbc;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final String unknownUserHash = encoder.encode("no such user");

    Passwords(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    String hash(String password) {
        int bytes = password == null ? 0 : password.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < 8 || bytes > 72) { // bcrypt chỉ dùng 72 byte đầu
            throw BusinessException.invalid("password must have 8 to 72 bytes");
        }
        return encoder.encode(password);
    }

    /** @param hash null = không có tài khoản này; vẫn tốn thời gian như thật, để không dò được email nào có tài khoản */
    boolean matches(String password, String hash) {
        boolean same = encoder.matches(password == null || password.getBytes(StandardCharsets.UTF_8).length > 72 ? "" : password, hash == null ? unknownUserHash : hash);
        return same && hash != null;
    }

    /** Người đang đăng nhập chứng minh lại mình là chủ tài khoản. */
    void check(long userId, String password) {
        String hash = jdbc.sql("SELECT password_hash FROM user_account WHERE id = ?").param(userId).query(String.class).optional()
                .orElseThrow(() -> BusinessException.unauthenticated("This account does not exist"));
        if (!matches(password, hash)) {
            throw new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "wrong-password", "The current password is wrong");
        }
    }
}
