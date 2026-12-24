package com.ticketing.inventory.internal;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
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
import com.ticketing.shared.Topics;

import tools.jackson.databind.json.JsonMapper;

/**
 * Ghi event kho vào Postgres theo lô: một transaction, và mỗi dòng {@code ga_inventory} chỉ UPDATE một lần (câu cuối, sau quota).
 * Nhận trùng an toàn: INSERT hold ON CONFLICT DO NOTHING, kết thúc hold bằng CAS, chỉ tính kho cho dòng thật sự đổi.
 * <p>
 * Postgres vẫn là chốt chặn cuối: nếu Redis cho qua nhiều hơn kho thật hoặc quá giới hạn mỗi user (ví dụ Redis mất dữ liệu), hold thừa bị từ chối.
 */
@Component
@V3Only
class LedgerWriter {

    static final String TOPIC = "inventory.reservations";
    private static final Logger log = LoggerFactory.getLogger(LedgerWriter.class);

    /** DB không nhận được cả lô: hết kho, hoặc user vượt giới hạn của đợt bán. */
    private static final class ShortageException extends RuntimeException {
        final boolean stock;

        ShortageException(boolean stock) {
            this.stock = stock;
        }
    }

    private final InventoryRepository repo;
    private final QuotaCounter quotaCounter;
    private final RedisStock stock;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final MeterRegistry meters;

    LedgerWriter(InventoryRepository repo, QuotaCounter quotaCounter, RedisStock stock, TransactionTemplate tx, JsonMapper json,
            MeterRegistry meters) {
        this.repo = repo;
        this.quotaCounter = quotaCounter;
        this.stock = stock;
        this.tx = tx;
        this.json = json;
        this.meters = meters;
    }

    @KafkaListener(id = "inventory-ledger", topics = Topics.PREFIX + TOPIC, batch = "true", containerFactory = "ledgerListenerFactory")
    void onBatch(List<String> messages) {
        apply(messages.stream().map(m -> json.readValue(m, HoldEvent.class)).toList());
    }

    void apply(List<HoldEvent> all) {
        List<HoldEvent> events = all.stream().filter(e -> e.type() != HoldEvent.Type.CHECKPOINT).toList();
        try {
            applyInOneTransaction(events);
        } catch (ShortageException e) {
            // Tìm đúng hold bị thừa: áp từng event theo thứ tự.
            for (HoldEvent event : events) {
                try {
                    applyInOneTransaction(List.of(event));
                } catch (ShortageException one) {
                    // Bên nào Redis đếm thiếu thì giữ nguyên số đã trừ/cộng, chỉ trả bên còn lại.
                    reject(event, !one.stock, one.stock, one.stock ? "stock" : "limit");
                }
            }
        }
        // Sau COMMIT. Lỗi ở đây → Kafka gửi lại cả lô → mọi bước trên là no-op, rồi settle lại.
        events.stream().collect(Collectors.groupingBy(HoldEvent::gaInventoryId, TreeMap::new, Collectors.toList()))
                .forEach(stock::settle);
        ofType(all, HoldEvent.Type.CHECKPOINT).forEach(c -> stock.nothingInFlight(c.gaInventoryId(), c.stockVersion()));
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
            repo.endHolds(ids(ofType(events, HoldEvent.Type.CONVERTED)), Hold.Status.CONVERTED); // bán vé: kho và quota không đổi
            Set<UUID> returned = new HashSet<>();
            for (HoldEvent e : ofType(events, HoldEvent.Type.RETURNED)) {
                if (repo.recordReturned(e.ticketId(), e.holdId()) && repo.takeFromSold(e.holdId(), null).isPresent()) {
                    returned.add(e.ticketId());
                }
            }
            // Gộp mọi thay đổi kho của lô; TreeMap → khoá các dòng kho theo thứ tự id.
            Map<Long, Integer> delta = new TreeMap<>();
            Map<QuotaKey, Integer> quota = new HashMap<>();
            Map<Long, Integer> limits = new HashMap<>();
            reserved.stream().filter(e -> e.perUserLimit() != null).forEach(e -> limits.put(e.salePhaseId(), e.perUserLimit()));
            for (HoldEvent e : events) {
                boolean changed = switch (e.type()) {
                    case RESERVED -> inserted.remove(e.holdId());
                    case RETURNED -> returned.remove(e.ticketId());
                    default -> ended.remove(e.holdId());
                };
                if (changed) {
                    int taken = e.type() == HoldEvent.Type.RESERVED ? e.quantity() : -e.quantity();
                    delta.merge(e.gaInventoryId(), -taken, Integer::sum);
                    if (e.salePhaseId() != null) {
                        quota.merge(new QuotaKey(e.userId(), e.salePhaseId()), taken, Integer::sum);
                    }
                }
            }
            quotaCounter.giveBack(quotas(quota, -1, limits));
            if (!quotaCounter.tryAcquire(quotas(quota, 1, limits))) {
                throw new ShortageException(false);
            }
            delta.forEach((ga, d) -> {
                if (d != 0 && !repo.adjustStock(ga, d)) {
                    throw new ShortageException(true);
                }
            });
            // Không INSERT được và cũng không phải nhận trùng: user đã có hold khác với cùng Idempotency-Key.
            Set<UUID> present = new HashSet<>(repo.existingHolds(ids(reserved)));
            return reserved.stream().filter(e -> !present.contains(e.holdId())).toList();
        });
        conflicts.forEach(e -> reject(e, true, true, "duplicate-key"));
    }

    private record QuotaKey(long userId, long salePhaseId) {
    }

    /** Các thay đổi quota cùng dấu với {@code sign}, đổi sang số dương. */
    private static List<Quota> quotas(Map<QuotaKey, Integer> changes, int sign, Map<Long, Integer> limits) {
        return changes.entrySet().stream().filter(c -> c.getValue() * sign > 0)
                .map(c -> new Quota(c.getKey().userId(), c.getKey().salePhaseId(), c.getValue() * sign,
                        // Thiếu giới hạn: event ghi trước khi có trường này. Redis đã kiểm tra rồi.
                        limits.getOrDefault(c.getKey().salePhaseId(), Integer.MAX_VALUE))).toList();
    }

    private void reject(HoldEvent e, boolean returnStock, boolean returnQuota, String reason) {
        if (e.type() == HoldEvent.Type.RESERVED) {
            stock.reject(e, returnStock, returnQuota);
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
