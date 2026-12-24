package com.ticketing.inventory.internal;

import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Đối soát Redis ↔ Postgres (invariant #5). Chỉ so khi không còn event đang bay ({@code unsettled == 0}); chỉ sửa khi
 * cùng một độ lệch xuất hiện ở hai lần liên tiếp mà kho không đổi, để không nhầm với thay đổi đang dở. Lấy DB làm chuẩn.
 * <p>
 * Redis failover có thể làm mất lần giảm {@code unsettled}, và bộ đếm kẹt lớn hơn 0 mãi. Nên khi nó khác 0 thì gửi một mốc đi cùng đường với
 * các event: mốc tới nơi mà kho không đổi thì đặt lại bộ đếm về 0.
 */
@Component
@V3Only
class StockReconciler {

    private static final Logger log = LoggerFactory.getLogger(StockReconciler.class);

    private record Drift(long version, int redis, int db) {
    }

    private final RedisStock stock;
    private final InventoryRepository repo;
    private final MeterRegistry meters;
    private final Map<Long, Drift> suspects = new HashMap<>();

    StockReconciler(RedisStock stock, InventoryRepository repo, MeterRegistry meters) {
        this.stock = stock;
        this.repo = repo;
        this.meters = meters;
    }

    @Scheduled(initialDelayString = "${ticketing.inventory.reconcile-interval}",
            fixedDelayString = "${ticketing.inventory.reconcile-interval}")
    synchronized void reconcile() {
        for (long ga : stock.knownInventories()) {
            var level = stock.level(ga);
            var db = repo.stockOf(ga);
            level.filter(l -> l.unsettled() != 0).ifPresent(l -> sendCheckpoint(ga, l));
            if (level.isEmpty() || db.isEmpty() || level.get().unsettled() != 0
                    || level.get().available() == db.get().available()) {
                suspects.remove(ga);
                continue;
            }
            Drift drift = new Drift(level.get().version(), level.get().available(), db.get().available());
            if (!drift.equals(suspects.put(ga, drift))) {
                continue; // lần đầu thấy: chờ lần sau xác nhận
            }
            suspects.remove(ga);
            if (stock.repair(ga, drift.version(), drift.db())) {
                log.warn("Repaired Redis stock of ga_inventory {}: {} -> {}", ga, drift.redis(), drift.db());
                meters.counter("ticketing.reconcile.repairs").increment();
            }
        }
    }

    /** Redis đầy thì từ chối mốc (nó làm stream dài thêm). Lần sau gửi lại; không được bỏ dở các kho còn lại. */
    private void sendCheckpoint(long ga, RedisStock.Level level) {
        try {
            stock.checkpoint(ga, level);
        } catch (RedisSystemException e) {
            log.warn("Cannot send a checkpoint for ga_inventory {}: {}", ga, e.getMostSpecificCause().getMessage());
        }
    }
}
