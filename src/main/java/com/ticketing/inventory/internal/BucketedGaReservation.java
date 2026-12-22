package com.ticketing.inventory.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * v2c — kho chia thành N dòng {@code ga_inventory_bucket}, trên nền v2b+precheck (khoá muộn + precheck).
 * <ol>
 * <li>{@link #plan} (ngoài transaction, không khoá): đọc các bucket, chọn ngẫu nhiên một bucket còn đủ vé.</li>
 * <li>Trong transaction: INSERT hold, hold_item (kèm sẵn {@code bucket_no}), rồi {@link #reserveBucket} là câu cuối:
 * conditional UPDATE đúng một dòng. Trượt = bucket vừa hết → {@link HoldService} rollback và chọn lại.</li>
 * <li>{@link #reserveAcrossBuckets}: vẫn trượt, hoặc vé lẻ (tổng đủ nhưng không bucket nào đủ, HANDOFF §9) → khoá mọi
 * bucket theo thứ tự, gom vé, trừ. Chỉ báo hết vé khi tổng thật sự không đủ.</li>
 * </ol>
 * Không chọn bucket hay ghi {@code bucket_no} trong chính câu trừ kho (CTE, SKIP LOCKED): đã đo, mọi việc thêm vào
 * lúc đang giữ lock làm mất ~40% throughput (ADR-0007).
 * <p>
 * Deadlock: đường nhanh chỉ khoá một bucket mỗi transaction; mọi chỗ khoá nhiều bucket đều theo thứ tự bucket_no.
 * Kho không có bucket (tạo trước khi bật v2c) hoạt động như v2b+precheck.
 */
@Component
class BucketedGaReservation implements GaReservationStrategy {

    private final LockLatePrecheckGaReservation unbucketed;
    private final JdbcClient jdbc;
    private final MeterRegistry meters;

    BucketedGaReservation(LockLatePrecheckGaReservation unbucketed, JdbcClient jdbc, MeterRegistry meters) {
        this.unbucketed = unbucketed;
        this.jdbc = jdbc;
        this.meters = meters;
    }

    private record Bucket(int no, int available) {
    }

    @Override
    public InventoryProperties.GaStrategy kind() {
        return InventoryProperties.GaStrategy.V2C_BUCKETED;
    }

    @Override
    public boolean lockLate() {
        return true;
    }

    @Override
    public Placement plan(long gaInventoryId, int quantity) {
        List<Bucket> buckets = buckets(gaInventoryId, "");
        if (buckets.isEmpty()) {
            return unbucketed.plan(gaInventoryId, quantity);
        }
        if (sum(buckets) < quantity) {
            return Placement.SOLD_OUT;
        }
        List<Bucket> enough = buckets.stream().filter(b -> b.available() >= quantity).toList();
        return enough.isEmpty() ? Placement.ALL_BUCKETS
                : Placement.bucket(enough.get(ThreadLocalRandom.current().nextInt(enough.size())).no());
    }

    /** Chỉ dùng cho kho không có bucket. */
    @Override
    public boolean reserve(long gaInventoryId, int quantity) {
        return unbucketed.reserve(gaInventoryId, quantity);
    }

    @Override
    public boolean reserveBucket(long gaInventoryId, int bucketNo, int quantity) {
        return jdbc.sql("""
                UPDATE ga_inventory_bucket SET available = available - ?
                WHERE ga_inventory_id = ? AND bucket_no = ? AND available >= ?""")
                .params(quantity, gaInventoryId, bucketNo, quantity)
                .update() == 1;
    }

    @Override
    public OptionalInt reserveAcrossBuckets(long gaInventoryId, int quantity) {
        List<Bucket> buckets = new ArrayList<>(buckets(gaInventoryId, "FOR UPDATE"));
        if (sum(buckets) < quantity) {
            return OptionalInt.empty();
        }
        meters.counter("ticketing.inventory.bucket.lock-all").increment();
        buckets.sort(Comparator.comparingInt(Bucket::available).reversed());
        Bucket target = buckets.getFirst();
        int missing = quantity - target.available();
        for (Bucket donor : buckets.subList(1, buckets.size())) {
            if (missing <= 0) {
                break;
            }
            int take = Math.min(missing, donor.available());
            add(gaInventoryId, donor.no(), -take);
            missing -= take;
        }
        // Gom đủ rồi trừ ngay: target còn lại max(available - quantity, 0).
        add(gaInventoryId, target.no(), -Math.min(quantity, target.available()));
        return OptionalInt.of(target.no());
    }

    private List<Bucket> buckets(long gaInventoryId, String lock) {
        return jdbc.sql("SELECT bucket_no, available FROM ga_inventory_bucket WHERE ga_inventory_id = ? ORDER BY bucket_no "
                + lock)
                .param(gaInventoryId)
                .query((rs, i) -> new Bucket(rs.getInt(1), rs.getInt(2)))
                .list();
    }

    private static int sum(List<Bucket> buckets) {
        return buckets.stream().mapToInt(Bucket::available).sum();
    }

    private void add(long gaInventoryId, int bucketNo, int delta) {
        jdbc.sql("UPDATE ga_inventory_bucket SET available = available + ? WHERE ga_inventory_id = ? AND bucket_no = ?")
                .params(delta, gaInventoryId, bucketNo)
                .update();
    }
}
