package com.ticketing.resale.internal;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

import com.ticketing.payment.PayoutLedger;

@Component
class ResalePayouts implements PayoutLedger {

    private final JdbcClient jdbc;

    ResalePayouts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Map<UUID, Entry> find(Collection<UUID> references) {
        return jdbc.sql("SELECT order_id, status, amount, currency FROM resale_payout WHERE order_id = ANY(?)")
                .param(new SqlArrayValue("uuid", references.toArray()))
                .query((rs, i) -> Map.entry(rs.getObject(1, UUID.class), new Entry(state(rs.getString(2)), rs.getLong(3), rs.getString(4))))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private static State state(String status) {
        return switch (status) {
            case "PAID" -> State.SENT;
            case "WITHHELD", "CANCELLED" -> State.WITHHELD;
            default -> State.WAITING;
        };
    }

    @Override
    public Set<UUID> sentBetween(Instant from, Instant to) {
        return new HashSet<>(jdbc.sql("SELECT order_id FROM resale_payout WHERE status = 'PAID' AND updated_at >= ? AND updated_at < ?")
                .params(Timestamp.from(from), Timestamp.from(to)).query(UUID.class).list());
    }
}
