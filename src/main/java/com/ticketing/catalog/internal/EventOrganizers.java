package com.ticketing.catalog.internal;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.ticketing.identity.OrganizerLookup;

/** Hỏi ở mỗi request quản lý, không cache: giao sự kiện cho ban khác thì ban cũ mất quyền ngay. */
@Repository
class EventOrganizers implements OrganizerLookup {

    private final JdbcClient jdbc;

    EventOrganizers(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Long> organizerOf(Kind kind, long id) {
        if (kind == Kind.ORGANIZER) {
            return Optional.of(id);
        }
        String event = switch (kind) {
            case EVENT -> "?";
            case PERFORMANCE -> "(SELECT event_id FROM performance WHERE id = ?)";
            case PRICE_ZONE -> "(SELECT p.event_id FROM price_zone z JOIN performance p ON p.id = z.performance_id WHERE z.id = ?)";
            case ORGANIZER -> throw new IllegalStateException();
        };
        return jdbc.sql("SELECT organizer_id FROM event WHERE organizer_id IS NOT NULL AND id = " + event).param(id).query(Long.class).optional();
    }
}
