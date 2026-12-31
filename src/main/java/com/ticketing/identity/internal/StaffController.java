package com.ticketing.identity.internal;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.ForOrganizers;
import com.ticketing.identity.Organizers;
import com.ticketing.identity.StaffInvited;
import com.ticketing.identity.internal.AccountSessions.Session;
import com.ticketing.shared.BusinessException;

/** Người và máy quét của một ban tổ chức, do chính ban đó quản lý (ADR-0033). Admin làm được cho mọi ban. */
@RestController
class StaffController {

    private static final Logger log = LoggerFactory.getLogger(StaffController.class);
    private static final Duration INVITE_TTL = Duration.ofDays(7);
    private static final Set<String> ROLES = Set.of("ORGANIZER", "GATE");
    /** Không có 0/O, 1/I: người ta gõ tay vào máy quét. */
    private static final String LETTERS = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    /** Người mời bị cho nghỉ thì lời mời của họ không đưa thêm được ai vào. {@code :dev}: ở chế độ dev, người gọi chỉ là một con số. */
    private static final String INVITER_STILL_IN_CHARGE = """
            (:dev OR EXISTS (SELECT 1 FROM user_account b WHERE b.id = i.invited_by AND b.locked_at IS NULL
                AND (b.role = 'ADMIN' OR b.role = 'ORGANIZER' AND b.organizer_id = i.organizer_id)))""";

    record Member(long userId, String email, String role, boolean twoFactor, boolean locked) {
    }

    record Scanner(long userId, String name, String login) {
    }

    record Invite(long id, String email, String role, Instant expiresAt) {
    }

    record Staff(long organizerId, String name, List<Member> members, List<Scanner> scanners, List<Invite> invites) {
    }

    record InviteRequest(String email, String role) {
    }

    record ScannerRequest(String name) {
    }

    /** @param password chỉ đọc được lần này */
    record NewScanner(long userId, String name, String login, String password) {
        @Override
        public String toString() {
            return "NewScanner[" + login + "]";
        }
    }

    record MyInvite(long id, String organizer, String role, Instant expiresAt) {
    }

    record MyInvites(List<MyInvite> invites) {
    }

    private record Job(long organizerId, String role) {
    }

    private record Row(long id, String email, String role, boolean twoFactor, boolean locked, String scannerName) {
    }

    private final SecureRandom random = new SecureRandom();
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AccountSessions sessions;
    private final EndedSessionCache ended;
    private final Passwords passwords;
    private final Organizers organizers;
    private final IdentityProperties props;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    StaffController(JdbcClient jdbc, TransactionTemplate tx, AccountSessions sessions, EndedSessionCache ended, Passwords passwords, Organizers organizers,
            IdentityProperties props, ApplicationEventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.sessions = sessions;
        this.ended = ended;
        this.passwords = passwords;
        this.organizers = organizers;
        this.props = props;
        this.events = events;
        this.clock = clock;
    }

    // ---------- ban tổ chức ----------

    @ForOrganizers
    @GetMapping("/api/admin/organizers/{organizerId}/staff")
    Staff staff(@PathVariable long organizerId) {
        String name = name(organizerId);
        var rows = jdbc.sql("""
                SELECT u.id, u.email, u.role, EXISTS (SELECT 1 FROM two_factor t WHERE t.user_id = u.id AND t.secret IS NOT NULL), u.locked_at IS NOT NULL, u.scanner_name
                FROM user_account u WHERE u.organizer_id = ? AND (u.scanner_name IS NULL OR u.locked_at IS NULL) ORDER BY u.scanner_name, u.role DESC, u.email""")
                .param(organizerId).query((rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getBoolean(5), rs.getString(6))).list();
        var invites = jdbc.sql("SELECT i.id, i.email, i.role, i.expires_at FROM staff_invite i WHERE i.organizer_id = :organizer AND i.expires_at > :now AND "
                + INVITER_STILL_IN_CHARGE + " ORDER BY i.email")
                .param("organizer", organizerId).param("now", Timestamp.from(clock.instant())).param("dev", props.trustUserHeader())
                .query((rs, i) -> new Invite(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant())).list();
        return new Staff(organizerId, name,
                rows.stream().filter(r -> r.scannerName() == null).map(r -> new Member(r.id(), r.email(), r.role(), r.twoFactor(), r.locked())).toList(),
                rows.stream().filter(r -> r.scannerName() != null).map(r -> new Scanner(r.id(), r.scannerName(), r.email())).toList(), invites);
    }

    /** Câu trả lời giống nhau dù email đó có tài khoản hay không. Mời lại thì gia hạn và gửi thư lần nữa. */
    @ForOrganizers
    @PostMapping("/api/admin/organizers/{organizerId}/invites")
    @ResponseStatus(HttpStatus.CREATED)
    Invite invite(@PathVariable long organizerId, @RequestHeader("X-User-Id") long by, @RequestBody InviteRequest req) {
        String email = AuthController.validEmail(req.email());
        if (req.role() == null || !ROLES.contains(req.role())) {
            throw BusinessException.invalid("role must be ORGANIZER or GATE");
        }
        String organizer = name(organizerId);
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM user_account WHERE email = ? AND organizer_id = ? AND role = ?)").params(email, organizerId, req.role())
                .query(Boolean.class).single()) {
            throw new BusinessException(HttpStatus.CONFLICT, "already-member", "This person already does this job for you");
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(INVITE_TTL);
        return tx.execute(status -> {
            long id = jdbc.sql("""
                    INSERT INTO staff_invite (organizer_id, email, role, invited_by, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (organizer_id, email) DO UPDATE SET role = excluded.role, invited_by = excluded.invited_by, created_at = excluded.created_at,
                        expires_at = excluded.expires_at RETURNING id""")
                    .params(organizerId, email, req.role(), by, Timestamp.from(now), Timestamp.from(expiresAt)).query(Long.class).single();
            jdbc.sql("SELECT id FROM user_account WHERE email = ? AND email_verified_at IS NOT NULL").param(email).query(Long.class).optional()
                    .ifPresent(user -> events.publishEvent(new StaffInvited(user, id, organizer, req.role().equals("ORGANIZER"), now, expiresAt)));
            return new Invite(id, email, req.role(), expiresAt);
        });
    }

    @ForOrganizers
    @DeleteMapping("/api/admin/organizers/{organizerId}/invites/{inviteId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void withdraw(@PathVariable long organizerId, @PathVariable long inviteId) {
        jdbc.sql("DELETE FROM staff_invite WHERE id = ? AND organizer_id = ?").params(inviteId, organizerId).update();
    }

    /** Email chưa xác minh nên tài khoản này không lấy được vé: mất máy thì người nhặt được chỉ soát được vé. */
    @ForOrganizers
    @PostMapping("/api/admin/organizers/{organizerId}/scanners")
    ResponseEntity<NewScanner> addScanner(@PathVariable long organizerId, @RequestHeader("X-User-Id") long by, @RequestBody ScannerRequest req) {
        String name = req.name() == null ? "" : req.name().strip();
        if (name.isEmpty() || name.length() > 100) {
            throw BusinessException.invalid("name must have 1 to 100 characters");
        }
        name(organizerId);
        String login = "mayquet-" + letters(8).toLowerCase() + "@scanner.invalid"; // tên miền không bao giờ tồn tại (RFC 2606)
        String password = IntStream.range(0, 4).mapToObj(i -> letters(4)).collect(Collectors.joining("-"));
        String hash = passwords.hash(password);
        long id = jdbc.sql("INSERT INTO user_account (email, password_hash, role, organizer_id, scanner_name) VALUES (?, ?, 'GATE', ?, ?) RETURNING id")
                .params(login, hash, organizerId, name).query(Long.class).single();
        log.warn("Account {} added scanner {} for organizer {}", by, id, organizerId);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(new NewScanner(id, name, login, password));
    }

    /** Người thì trở lại làm người mua. Máy quét thì khoá hẳn, không xoá: danh sách phiên bị thu hồi đọc từ dòng này. */
    @ForOrganizers
    @DeleteMapping("/api/admin/organizers/{organizerId}/staff/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable long organizerId, @PathVariable long userId, @RequestHeader("X-User-Id") long by) {
        if (userId == by) {
            throw new BusinessException(HttpStatus.CONFLICT, "own-account", "Someone else has to remove you"); // ban không tự thành rỗng
        }
        tx.executeWithoutResult(status -> {
            if (jdbc.sql("""
                    UPDATE user_account SET role = CASE WHEN scanner_name IS NULL THEN 'USER' ELSE role END,
                        organizer_id = CASE WHEN scanner_name IS NULL THEN NULL ELSE organizer_id END,
                        locked_at = CASE WHEN scanner_name IS NULL THEN locked_at ELSE coalesce(locked_at, now()) END
                    WHERE id = ? AND organizer_id = ?""").params(userId, organizerId).update() == 1) {
                sessions.end(userId);
                log.warn("Account {} removed {} from organizer {}", by, userId, organizerId);
            }
        });
        ended.refresh();
    }

    private String name(long organizerId) {
        return organizers.name(organizerId).orElseThrow(() -> BusinessException.notFound("organizer", organizerId));
    }

    private String letters(int n) {
        return random.ints(n, 0, LETTERS.length()).collect(StringBuilder::new, (s, i) -> s.append(LETTERS.charAt(i)), StringBuilder::append).toString();
    }

    // ---------- người được mời ----------

    /** Chỉ chủ đã xác minh của email mới thấy. */
    @GetMapping("/api/auth/invites")
    MyInvites mine(@RequestHeader("X-User-Id") long userId) {
        return new MyInvites(jdbc.sql("""
                SELECT i.id, o.name, i.role, i.expires_at FROM staff_invite i JOIN organizer o ON o.id = i.organizer_id
                JOIN user_account u ON u.email = i.email AND u.email_verified_at IS NOT NULL
                WHERE u.id = :user AND i.expires_at > :now AND""" + " " + INVITER_STILL_IN_CHARGE + " ORDER BY i.id")
                .param("user", userId).param("now", Timestamp.from(clock.instant())).param("dev", props.trustUserHeader())
                .query((rs, i) -> new MyInvite(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant())).list());
    }

    /** @return phiên mang quyền mới; mọi phiên cũ kết thúc */
    @PostMapping("/api/auth/invites/{inviteId}/accept")
    Session accept(@PathVariable long inviteId, @RequestHeader("X-User-Id") long userId,
            @RequestAttribute(name = IdentityFilter.TWO_FACTOR_ATTRIBUTE, required = false) Boolean twoFactorPassed) {
        Session fresh = tx.execute(status -> {
            Job job = jdbc.sql("DELETE FROM staff_invite i USING user_account u WHERE i.id = :invite AND u.id = :user AND u.email = i.email"
                    + " AND u.email_verified_at IS NOT NULL AND i.expires_at > :now AND " + INVITER_STILL_IN_CHARGE + " RETURNING i.organizer_id, i.role")
                    .param("invite", inviteId).param("user", userId).param("now", Timestamp.from(clock.instant())).param("dev", props.trustUserHeader())
                    .query((rs, i) -> new Job(rs.getLong(1), rs.getString(2))).optional()
                    .orElseThrow(() -> new BusinessException(HttpStatus.GONE, "invite-gone", "This invitation was withdrawn or has expired"));
            // Đang làm cho ban khác, hoặc là admin: không để một cú bấm làm mất quyền cũ
            if (jdbc.sql("UPDATE user_account SET role = ?, organizer_id = ? WHERE id = ? AND (role = 'USER' OR organizer_id = ?)")
                    .params(job.role(), job.organizerId(), userId, job.organizerId()).update() == 0) {
                throw new BusinessException(HttpStatus.CONFLICT, "already-staff", "This account already has another job");
            }
            sessions.end(userId);
            log.warn("Account {} joined organizer {} as {}", userId, job.organizerId(), job.role());
            return sessions.open(userId, Boolean.TRUE.equals(twoFactorPassed));
        });
        ended.refresh();
        return fresh;
    }

    @DeleteMapping("/api/auth/invites/{inviteId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decline(@PathVariable long inviteId, @RequestHeader("X-User-Id") long userId) {
        jdbc.sql("DELETE FROM staff_invite i USING user_account u WHERE i.id = ? AND u.id = ? AND u.email = i.email AND u.email_verified_at IS NOT NULL")
                .params(inviteId, userId).update();
    }
}
