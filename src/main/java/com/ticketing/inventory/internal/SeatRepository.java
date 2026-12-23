package com.ticketing.inventory.internal;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

import com.ticketing.inventory.SeatPosition;

@Repository
class SeatRepository {

    private final JdbcClient jdbc;

    SeatRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insert(long performanceId, long sectionId, long priceZoneId, List<SeatPosition> seats) {
        jdbc.sql("""
                INSERT INTO seat_inventory (performance_id, section_id, price_zone_id, seat_id, row_no, seat_number)
                SELECT ?, ?, ?, * FROM unnest(?, ?, ?)""")
                .params(performanceId, sectionId, priceZoneId, array("bigint", seats, SeatPosition::seatId),
                        array("int", seats, SeatPosition::rowNo), array("int", seats, SeatPosition::number))
                .update();
    }

    Map<Long, Long> sections(long performanceId) {
        return pairs(jdbc.sql("SELECT DISTINCT section_id, price_zone_id FROM seat_inventory WHERE performance_id = ?")
                .param(performanceId));
    }

    Map<Long, Long> priceZones(long performanceId, Collection<Long> seatIds) {
        return pairs(jdbc.sql("SELECT seat_id, price_zone_id FROM seat_inventory WHERE performance_id = ? AND seat_id = ANY(?)")
                .params(performanceId, ids(seatIds)));
    }

    record PlacedSeat(long priceZoneId, long sectionId, SeatPosition position) {
    }

    /** Mọi ghế của suất diễn, ghế tốt trước. */
    List<PlacedSeat> layout(long performanceId) {
        return jdbc.sql("""
                SELECT price_zone_id, section_id, seat_id, row_no, seat_number FROM seat_inventory
                WHERE performance_id = ? ORDER BY row_no, section_id, seat_number""")
                .param(performanceId)
                .query((rs, i) -> new PlacedSeat(rs.getLong(1), rs.getLong(2),
                        new SeatPosition(rs.getLong(3), rs.getInt(4), rs.getInt(5))))
                .list();
    }

    /** Ghế không mua được (HELD, SOLD, BLOCKED), tăng dần theo id. */
    long[] unavailable(long performanceId) {
        return jdbc.sql("SELECT seat_id FROM seat_inventory WHERE performance_id = ? AND status <> 'AVAILABLE' ORDER BY seat_id")
                .param(performanceId).query(Long.class).list().stream().mapToLong(Long::longValue).toArray();
    }

    boolean anyAvailable(long performanceId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM seat_inventory WHERE performance_id = ? AND status = 'AVAILABLE')")
                .param(performanceId).query(Boolean.class).single();
    }

    record SeatStatus(long seatId, boolean available) {
    }

    /** @param replay hold đã tạo với cùng (user, Idempotency-Key); null = chưa có */
    record Precheck(UUID replay, List<SeatStatus> statuses) {
    }

    /**
     * Trạng thái ghế và hold cũ của cùng request, đọc trong một câu nên cùng một thời điểm: nếu ghế đã bị chính bản song song
     * của request này giữ thì chắc chắn thấy cả hold đó. Không lock.
     */
    Precheck precheck(long performanceId, List<Long> seatIds, long userId, String idempotencyKey) {
        record Row(UUID replay, SeatStatus status) {
        }
        List<Row> rows = jdbc.sql("""
                SELECT r.id, s.seat_id, s.status = 'AVAILABLE'
                FROM (SELECT (SELECT id FROM hold WHERE user_id = ? AND idempotency_key = ?) AS id) r
                LEFT JOIN seat_inventory s ON s.performance_id = ? AND s.seat_id = ANY(?)""")
                .params(userId, idempotencyKey, performanceId, ids(seatIds))
                .query((rs, i) -> new Row(rs.getObject(1, UUID.class),
                        rs.getObject(2) == null ? null : new SeatStatus(rs.getLong(2), rs.getBoolean(3))))
                .list();
        return new Precheck(rows.getFirst().replay(), rows.stream().map(Row::status).filter(Objects::nonNull).toList());
    }

    /** Không lock. Ghế không thuộc suất diễn thì không có trong kết quả. */
    List<SeatStatus> statuses(long performanceId, Collection<Long> seatIds) {
        return jdbc.sql("SELECT seat_id, status = 'AVAILABLE' FROM seat_inventory WHERE performance_id = ? AND seat_id = ANY(?)")
                .params(performanceId, ids(seatIds))
                .query((rs, i) -> new SeatStatus(rs.getLong(1), rs.getBoolean(2))).list();
    }

    /**
     * AVAILABLE → HELD. Gọi trong transaction, là câu cuối trước COMMIT.
     *
     * @return các ghế giữ được; thiếu so với yêu cầu thì bên gọi phải rollback
     */
    List<Long> hold(SeatProperties.Strategy strategy, long performanceId, List<Long> seatIds, UUID holdId) {
        if (strategy != SeatProperties.Strategy.CONDITIONAL_UPDATE) {
            List<Long> locked = jdbc.sql("""
                    SELECT seat_id FROM seat_inventory
                    WHERE performance_id = ? AND seat_id = ANY(?) AND status = 'AVAILABLE'
                    ORDER BY seat_id FOR UPDATE %s"""
                    .formatted(strategy == SeatProperties.Strategy.SKIP_LOCKED ? "SKIP LOCKED" : ""))
                    .params(performanceId, ids(seatIds)).query(Long.class).list();
            if (locked.size() < seatIds.size()) {
                return locked;
            }
        }
        return jdbc.sql("""
                UPDATE seat_inventory SET status = 'HELD', hold_id = ?, version = version + 1, updated_at = now()
                WHERE performance_id = ? AND seat_id = ANY(?) AND status = 'AVAILABLE' RETURNING seat_id""")
                .params(holdId, performanceId, ids(seatIds)).query(Long.class).list();
    }

    private static Map<Long, Long> pairs(JdbcClient.StatementSpec sql) {
        return sql.query((rs, i) -> Map.entry(rs.getLong(1), rs.getLong(2))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static SqlArrayValue ids(Collection<Long> seatIds) {
        return new SqlArrayValue("bigint", seatIds.toArray());
    }

    private static <T> SqlArrayValue array(String type, List<T> rows, Function<T, ?> column) {
        return new SqlArrayValue(type, rows.stream().map(column).toArray());
    }
}
