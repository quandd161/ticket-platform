package com.ticketing.inventory.internal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ghi event kho vào Postgres theo lô: một transaction, và mỗi dòng {@code ga_inventory} chỉ UPDATE một lần (câu cuối).
 * Nhận trùng an toàn: INSERT hold ON CONFLICT DO NOTHING, kết thúc hold bằng CAS, chỉ tính kho cho dòng thật sự đổi.
 * <p>
 * Postgres vẫn là chốt chặn cuối: nếu Redis cho qua nhiều hơn kho thật (ví dụ Redis mất dữ liệu), hold thừa bị từ chối.
 */
@Component
@V3Only
class LedgerWriter {

    static final String TOPIC = "inventory.reservations";
    private static final Logger log = LoggerFactory.getLogger(LedgerWriter.class);

    /** Kho trong DB không đủ cho cả lô. */
    private static final class ShortageException extends RuntimeException {
    }

    private final InventoryRepository repo;
    private final RedisStock stock;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final MeterRegistry meters;

    LedgerWriter(InventoryRepository repo, RedisStock stock, TransactionTemplate tx, JsonMapper json, MeterRegistry meters) {
        this.repo = repo;
        this.stock = stock;
        this.tx = tx;
        this.json = json;
        this.meters = meters;
    }

    @KafkaListener(id = "inventory-ledger", topics = TOPIC, batch = "true", containerFactory = "ledgerListenerFactory")
    void onBatch(List<String> messages) {
        apply(messages.stream().map(m -> json.readValue(m, HoldEvent.class)).toList());
    }

    void apply(List<HoldEvent> events) {
        try {
            applyInOneTransaction(events);
        } catch (ShortageException e) {
            // Tìm đúng hold bị thừa: áp từng event theo thứ tự.
            for (HoldEvent event : events) {
                try {
                    applyInOneTransaction(List.of(event));
                } catch (ShortageException one) {
                    reject(event, false, "stock");
                }
            }
        }
        // Sau COMMIT. Lỗi ở đây → Kafka gửi lại cả lô → mọi bước trên là no-op, rồi settle lại.
        events.stream().collect(Collectors.groupingBy(HoldEvent::gaInventoryId, TreeMap::new, Collectors.toList()))
                .forEach(stock::settle);
        meters.counter("ticketing.ledger.events").increment(events.size());
        meters.counter("ticketing.ledger.batches").increment();
    }

    private void applyInOneTransaction(List<HoldEvent> events) {
        List<HoldEvent> reserved = ofType(events, HoldEvent.Type.RESERVED);
        List<HoldEvent> conflicts = tx.execute(status -> {
            Set<UUID> inserted = new HashSet<>(repo.insertHoldsIgnoringDuplicates(reserved));
            Set<UUID> ended = new HashSet<>();
            for (var type : List.of(HoldEvent.Type.RELEASED, HoldEvent.Type.EXPIRED)) {
                ended.addAll(repo.endHolds(ids(ofType(events, type)), Hold.Status.valueOf(type.name())));
            }
            // Gộp mọi thay đổi kho của lô; TreeMap → khoá các dòng kho theo thứ tự id.
            Map<Long, Integer> delta = new TreeMap<>();
            for (HoldEvent e : events) {
                boolean changed = e.type() == HoldEvent.Type.RESERVED ? inserted.remove(e.holdId()) : ended.remove(e.holdId());
                if (changed) {
                    delta.merge(e.gaInventoryId(), e.type() == HoldEvent.Type.RESERVED ? -e.quantity() : e.quantity(), Integer::sum);
                }
            }
            delta.forEach((ga, d) -> {
                if (d != 0 && !repo.adjustStock(ga, d)) {
                    throw new ShortageException();
                }
            });
            // Không INSERT được và cũng không phải nhận trùng: user đã có hold khác với cùng Idempotency-Key.
            Set<UUID> present = new HashSet<>(repo.existingHolds(ids(reserved)));
            return reserved.stream().filter(e -> !present.contains(e.holdId())).toList();
        });
        conflicts.forEach(e -> reject(e, true, "duplicate-key"));
    }

    private void reject(HoldEvent e, boolean returnStock, String reason) {
        if (e.type() == HoldEvent.Type.RESERVED) {
            stock.reject(e, returnStock);
            log.error("Ledger rejected hold {} of ga_inventory {} ({})", e.holdId(), e.gaInventoryId(), reason);
            meters.counter("ticketing.ledger.rejected", "reason", reason).increment();
        }
    }

    private static List<HoldEvent> ofType(Collection<HoldEvent> events, HoldEvent.Type type) {
        return events.stream().filter(e -> e.type() == type).toList();
    }

    private static List<UUID> ids(List<HoldEvent> events) {
        return new ArrayList<>(events.stream().map(HoldEvent::holdId).distinct().toList());
    }
}
