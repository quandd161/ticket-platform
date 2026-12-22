package com.ticketing.waitingroom.internal;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class RoomRepository {

    private final JdbcClient jdbc;

    RoomRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Room> all() {
        return jdbc.sql("SELECT performance_id, opens_at, admit_per_second, max_active, pass_ttl_seconds FROM waiting_room")
                .query((rs, i) -> new Room(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getInt(3), rs.getInt(4),
                        Duration.ofSeconds(rs.getLong(5)))).list();
    }

    /** @return false nếu suất diễn không tồn tại */
    boolean save(Room r) {
        return jdbc.sql("""
                INSERT INTO waiting_room (performance_id, opens_at, admit_per_second, max_active, pass_ttl_seconds)
                SELECT id, ?, ?, ?, ? FROM performance WHERE id = ?
                ON CONFLICT (performance_id) DO UPDATE SET opens_at = excluded.opens_at,
                    admit_per_second = excluded.admit_per_second, max_active = excluded.max_active,
                    pass_ttl_seconds = excluded.pass_ttl_seconds""")
                .params(Timestamp.from(r.opensAt()), r.admitPerSecond(), r.maxActive(), r.passTtl().toSeconds(), r.performanceId())
                .update() == 1;
    }

    void delete(long performanceId) {
        jdbc.sql("DELETE FROM waiting_room WHERE performance_id = ?").param(performanceId).update();
    }
}
