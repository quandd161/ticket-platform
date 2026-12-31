package com.ticketing.identity.internal;

import java.time.Instant;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ticketing.identity.Organizers;
import com.ticketing.identity.TwoFactorChanged.What;
import com.ticketing.shared.BusinessException;

/** Cấp quyền và khoá tài khoản. Cả hai đều kết thúc các phiên đang mở: token cũ còn mang quyền cũ. */
@RestController
class AccountAdmin {

    private static final Logger log = LoggerFactory.getLogger(AccountAdmin.class);
    private static final Set<String> ROLES = Set.of("USER", "ADMIN", "ORGANIZER", "GATE");

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Account(long id, String email, String role, boolean emailVerified, boolean locked, Instant createdAt, boolean twoFactor, Long organizerId, String organizer) {
    }

    /** @param organizerId bắt buộc với {@code ORGANIZER}. Với {@code GATE}: trống = quét được vé của mọi sự kiện */
    record RoleRequest(String role, Long organizerId) {
    }

    private final JdbcClient jdbc;
    private final AccountSessions sessions;
    private final EndedSessionCache ended;
    private final TransactionTemplate tx;
    private final Organizers organizers;
    private final TwoFactor twoFactor;

    AccountAdmin(JdbcClient jdbc, AccountSessions sessions, EndedSessionCache ended, TransactionTemplate tx, Organizers organizers, TwoFactor twoFactor) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.ended = ended;
        this.tx = tx;
        this.organizers = organizers;
        this.twoFactor = twoFactor;
    }

    @GetMapping("/api/admin/users")
    Account byEmail(@RequestParam String email) {
        return find("email", email.strip().toLowerCase(Locale.ROOT));
    }

    @GetMapping("/api/admin/users/{userId}")
    Account byId(@PathVariable long userId) {
        return find("id", userId);
    }

    @PutMapping("/api/admin/users/{userId}/role")
    Account setRole(@PathVariable long userId, @RequestHeader("X-User-Id") long admin, @RequestBody RoleRequest req) {
        if (req.role() == null || !ROLES.contains(req.role())) {
            throw BusinessException.invalid("role must be one of USER, ADMIN, ORGANIZER, GATE");
        }
        Long organizer = req.organizerId();
        if (organizer == null ? req.role().equals("ORGANIZER") : !req.role().equals("ORGANIZER") && !req.role().equals("GATE")) {
            throw BusinessException.invalid("organizerId is required for ORGANIZER, optional for GATE, and not used for other roles");
        }
        if (organizer != null) {
            organizers.name(organizer).orElseThrow(() -> BusinessException.notFound("organizer", organizer));
        }
        return change(userId, admin, "role = ?, organizer_id = ?", "role " + req.role() + (organizer == null ? "" : " of organizer " + organizer), req.role(), organizer);
    }

    @PutMapping("/api/admin/users/{userId}/lock")
    Account lock(@PathVariable long userId, @RequestHeader("X-User-Id") long admin) {
        return change(userId, admin, "locked_at = coalesce(locked_at, now())", "locked");
    }

    @DeleteMapping("/api/admin/users/{userId}/lock")
    Account unlock(@PathVariable long userId, @RequestHeader("X-User-Id") long admin) {
        return change(userId, admin, "locked_at = NULL", "unlocked");
    }

    /** Mất cả điện thoại lẫn mã dự phòng. Người này đăng nhập lại chỉ bằng mật khẩu; là admin thì phải cài lại mới làm được việc của admin. */
    @DeleteMapping("/api/admin/users/{userId}/two-factor")
    Account removeTwoFactor(@PathVariable long userId, @RequestHeader("X-User-Id") long admin) {
        return change(userId, admin, "two-factor removed", () -> twoFactor.turnOff(userId, What.REMOVED_BY_ADMIN));
    }

    private Account change(long userId, long admin, String set, String what, Object... params) {
        return change(userId, admin, what, () -> jdbc.sql("UPDATE user_account SET " + set + " WHERE id = " + userId).params(params).update());
    }

    private Account change(long userId, long admin, String what, Runnable write) {
        if (userId == admin) {
            throw new BusinessException(HttpStatus.CONFLICT, "own-account", "Another admin has to do this to your account"); // luôn còn lại ít nhất một admin
        }
        tx.executeWithoutResult(status -> {
            byId(userId); // không có thì 404
            write.run();
            sessions.end(userId);
        });
        ended.refresh();
        log.warn("Admin {} changed account {}: {}", admin, userId, what);
        return byId(userId);
    }

    private Account find(String column, Object value) {
        return jdbc.sql("SELECT u.id, u.email, u.role, u.email_verified_at IS NOT NULL, u.locked_at IS NOT NULL, u.created_at, o.id, o.name,"
                + " EXISTS (SELECT 1 FROM two_factor t WHERE t.user_id = u.id AND t.secret IS NOT NULL)"
                + " FROM user_account u LEFT JOIN organizer o ON o.id = u.organizer_id WHERE u." + column + " = ?").param(value)
                .query((rs, i) -> new Account(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getBoolean(5), rs.getTimestamp(6).toInstant(),
                        rs.getBoolean(9), rs.getObject(7, Long.class), rs.getString(8)))
                .optional().orElseThrow(() -> BusinessException.notFound("user", value));
    }
}
