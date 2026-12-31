package com.ticketing.identity.internal;

import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.TwoFactorChanged.What;
import com.ticketing.identity.internal.AccountSessions.Session;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.QrSvg;

/** Bật đăng nhập hai lớp cho tài khoản của mình. Admin bắt buộc phải bật; người khác thì tuỳ (ADR-0032). */
@RestController
class TwoFactorController {

    /** @param code khi đang bật rồi: mã của máy cũ, hoặc một mã dự phòng */
    record SetupRequest(String password, String code) {
        @Override
        public String toString() {
            return "SetupRequest[]";
        }
    }

    /** @param qr ảnh SVG */
    record SetupAnswer(String secret, String uri, String qr) {
        @Override
        public String toString() {
            return "SetupAnswer[]";
        }
    }

    record CodeRequest(String code) {
    }

    record TurnedOn(List<String> recoveryCodes, Session session) {
        @Override
        public String toString() {
            return "TurnedOn[]";
        }
    }

    private record Owner(String email, String role) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final TwoFactor twoFactor;
    private final AccountSessions sessions;
    private final EndedSessionCache ended;
    private final Passwords passwords;

    TwoFactorController(JdbcClient jdbc, TransactionTemplate tx, TwoFactor twoFactor, AccountSessions sessions, EndedSessionCache ended, Passwords passwords) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.twoFactor = twoFactor;
        this.sessions = sessions;
        this.ended = ended;
        this.passwords = passwords;
    }

    /** Hỏi lại mật khẩu: ai nhặt được một phiên đang mở không được khoá chủ thật ở ngoài. */
    @PostMapping("/api/auth/two-factor/setup")
    ResponseEntity<SetupAnswer> setup(@RequestHeader("X-User-Id") long userId, @RequestBody SetupRequest req) {
        passwords.check(userId, req.password());
        if (twoFactor.on(userId)) {
            twoFactor.check(userId, req.code());
        }
        var setup = twoFactor.begin(userId, owner(userId).email());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SetupAnswer(setup.secret(), setup.uri(), QrSvg.of(setup.uri())));
    }

    /** Mọi phiên khác kết thúc: chúng được mở khi chỉ cần mật khẩu. */
    @PostMapping("/api/auth/two-factor/turn-on")
    ResponseEntity<TurnedOn> turnOn(@RequestHeader("X-User-Id") long userId, @RequestBody CodeRequest req) {
        var codes = twoFactor.turnOn(userId, req.code(), () -> sessions.end(userId));
        ended.refresh();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new TurnedOn(codes, sessions.open(userId, true)));
    }

    @PostMapping("/api/auth/two-factor/turn-off")
    Session turnOff(@RequestHeader("X-User-Id") long userId, @RequestBody CodeRequest req) {
        if (owner(userId).role().equals("ADMIN")) {
            throw new BusinessException(HttpStatus.CONFLICT, "two-factor-mandatory", "Admins cannot turn this off");
        }
        if (twoFactor.on(userId)) {
            twoFactor.check(userId, req.code());
            tx.executeWithoutResult(status -> {
                twoFactor.turnOff(userId, What.TURNED_OFF);
                sessions.end(userId);
            });
            ended.refresh();
        }
        return sessions.open(userId, false);
    }

    private Owner owner(long userId) {
        return jdbc.sql("SELECT email, role FROM user_account WHERE id = ?").param(userId).query((rs, i) -> new Owner(rs.getString(1), rs.getString(2))).optional()
                .orElseThrow(() -> BusinessException.unauthenticated("This account does not exist"));
    }
}
