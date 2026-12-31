package com.ticketing.identity.internal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.Organizers;
import com.ticketing.shared.BusinessException;

/** Tạo ban tổ chức và xem ai đang làm việc cho họ (ADR-0031). Thêm hay bớt người thì qua {@link AccountAdmin} hoặc {@link StaffController}. */
@RestController
class OrganizerAdmin implements Organizers {

    private static final Logger log = LoggerFactory.getLogger(OrganizerAdmin.class);
    private static final int MAX_NAME = 200;

    record CreateOrganizer(String name) {
    }

    record Member(long userId, String email, String role) {
    }

    record Organizer(long id, String name, Instant createdAt, List<Member> members) {
    }

    record OrganizerList(List<Organizer> organizers) {
    }

    private final JdbcClient jdbc;

    OrganizerAdmin(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Theo tên. */
    @GetMapping("/api/admin/organizers")
    OrganizerList all() {
        var found = new LinkedHashMap<Long, Organizer>();
        jdbc.sql("""
                SELECT o.id, o.name, o.created_at, u.id, u.email, u.role FROM organizer o LEFT JOIN user_account u ON u.organizer_id = o.id AND u.scanner_name IS NULL
                ORDER BY lower(o.name), u.email""")
                .query(rs -> {
                    long id = rs.getLong(1);
                    if (!found.containsKey(id)) {
                        found.put(id, new Organizer(id, rs.getString(2), rs.getTimestamp(3).toInstant(), new ArrayList<>()));
                    }
                    if (rs.getString(5) != null) {
                        found.get(id).members().add(new Member(rs.getLong(4), rs.getString(5), rs.getString(6)));
                    }
                });
        return new OrganizerList(List.copyOf(found.values()));
    }

    @PostMapping("/api/admin/organizers")
    @ResponseStatus(HttpStatus.CREATED)
    Organizer create(@RequestHeader("X-User-Id") long admin, @RequestBody CreateOrganizer req) {
        String name = req.name() == null ? "" : req.name().strip();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw BusinessException.invalid("name must have 1 to " + MAX_NAME + " characters");
        }
        try {
            Organizer made = jdbc.sql("INSERT INTO organizer (name) VALUES (?) RETURNING id, name, created_at").param(name)
                    .query((rs, i) -> new Organizer(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toInstant(), List.of())).single();
            log.warn("Admin {} created organizer {}: {}", admin, made.id(), name);
            return made;
        } catch (DuplicateKeyException e) {
            throw new BusinessException(HttpStatus.CONFLICT, "organizer-exists", "An organizer with this name already exists");
        }
    }

    @Override
    public Optional<String> name(long organizerId) {
        return jdbc.sql("SELECT name FROM organizer WHERE id = ?").param(organizerId).query(String.class).optional();
    }
}
