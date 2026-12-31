package com.ticketing.identity.internal;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.ticketing.identity.EndedSessions;
import com.ticketing.shared.BusinessException;

/** Mở phiên (cấp token) và kết thúc mọi phiên của một tài khoản (ADR-0015 mục 7). */
@Component
class AccountSessions implements EndedSessions {

    private static final Logger log = LoggerFactory.getLogger(AccountSessions.class);

    /**
     * @param emailVerified chưa thì gọi {@code verify-email} rồi dùng token mới: token này không giữ được vé
     * @param twoFactor     đăng nhập hai lớp đang bật. Admin mà chưa bật thì token này không gọi được API quản lý
     * @param organizerId   ban tổ chức của người này
     * @param organizer     tên ban tổ chức của người này
     */
    record Session(long userId, String accessToken, Instant expiresAt, boolean emailVerified, String role, boolean twoFactor,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long organizerId, @JsonInclude(JsonInclude.Include.NON_NULL) String organizer) {
    }

    private record Row(String role, boolean verified, int generation, boolean locked, Long organizerId, String organizer, boolean twoFactor) {
    }

    private final JdbcClient jdbc;
    private final Tokens tokens;
    private final IdentityProperties props;
    private final Clock clock;

    AccountSessions(JdbcClient jdbc, Tokens tokens, IdentityProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.props = props;
        this.clock = clock;
    }

    /**
     * Bên gọi đã xác thực người này. Mọi token đều cấp ở đây, nên không đường nào bỏ qua được lớp thứ hai.
     *
     * @param passedTwoFactor vừa gõ đúng mã thứ hai, hoặc đổi từ một phiên đã làm việc đó
     */
    Session open(long userId, boolean passedTwoFactor) {
        appointFirstAdmin(userId);
        Row a = jdbc.sql("""
                SELECT u.role, u.email_verified_at IS NOT NULL, u.session_generation, u.locked_at IS NOT NULL, o.id, o.name,
                    EXISTS (SELECT 1 FROM two_factor t WHERE t.user_id = u.id AND t.secret IS NOT NULL)
                FROM user_account u LEFT JOIN organizer o ON o.id = u.organizer_id WHERE u.id = ?""").param(userId)
                .query((rs, i) -> new Row(rs.getString(1), rs.getBoolean(2), rs.getInt(3), rs.getBoolean(4), rs.getObject(5, Long.class), rs.getString(6), rs.getBoolean(7)))
                .optional()
                .orElseThrow(() -> BusinessException.unauthenticated("This account does not exist"));
        if (a.locked()) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "account-locked", "This account is locked, contact support");
        }
        if (a.twoFactor() && !passedTwoFactor) {
            throw TwoFactor.codeRequired();
        }
        var token = tokens.issue(new Tokens.Identity(userId, a.role(), a.verified(), a.generation(), a.organizerId(), a.twoFactor()));
        return new Session(userId, token.accessToken(), token.expiresAt(), a.verified(), a.role(), a.twoFactor(), a.organizerId(), a.organizer());
    }

    /** Hệ thống mới chưa có admin nào để cấp quyền cho ai: chủ của {@code ADMIN_EMAIL} là người đầu tiên. */
    private void appointFirstAdmin(long userId) {
        if (!props.adminEmail().isBlank() && jdbc.sql("""
                UPDATE user_account SET role = 'ADMIN', organizer_id = NULL WHERE id = ? AND email = lower(?) AND email_verified_at IS NOT NULL AND role <> 'ADMIN'""")
                .params(userId, props.adminEmail().strip()).update() == 1) {
            log.warn("Account {} is now an admin (ticketing.identity.admin-email)", userId);
        }
    }

    /** Mọi token đã cấp thôi có hiệu lực, ở mọi service, sau tối đa một vòng làm mới của {@link EndedSessionCache}. */
    void end(long userId) {
        jdbc.sql("UPDATE user_account SET session_generation = session_generation + 1, sessions_ended_at = ? WHERE id = ?")
                .params(Timestamp.from(clock.instant()), userId).update();
    }

    @Override
    public Map<Long, Integer> endedSince(Instant since) {
        Map<Long, Integer> found = new HashMap<>();
        jdbc.sql("SELECT id, session_generation FROM user_account WHERE sessions_ended_at >= ?").param(Timestamp.from(since))
                .query(rs -> {
                    found.put(rs.getLong(1), rs.getInt(2));
                });
        return found;
    }
}
