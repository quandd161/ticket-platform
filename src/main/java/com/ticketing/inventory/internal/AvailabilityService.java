package com.ticketing.inventory.internal;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.stereotype.Service;

/**
 * Trạng thái ghế và số vé đứng còn lại, đọc qua ảnh chụp dùng chung. Khi ảnh hết hạn giữa lúc cao tải chỉ một request đọc
 * DB, các request khác chờ nó. Ảnh có thể trễ, nên việc giữ ghế luôn được kiểm tra lại trong DB.
 */
@Service
class AvailabilityService {

    /** @param readAt thời điểm ngay trước khi đọc DB */
    private record Cached(Availability value, long readAt) {
    }

    private final InventoryRepository inventory;
    private final SeatRepository seats;
    private final SeatProperties props;
    private final Clock clock;
    private final ConcurrentMap<Long, Cached> snapshots = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, SeatPlan> plans = new ConcurrentHashMap<>();

    AvailabilityService(InventoryRepository inventory, SeatRepository seats, SeatProperties props, Clock clock) {
        this.inventory = inventory;
        this.seats = seats;
        this.props = props;
        this.clock = clock;
    }

    /** Rỗng nếu suất diễn không có kho nào. */
    Optional<Availability> current(long performanceId) {
        return notOlderThan(performanceId, props.availabilityCache());
    }

    /** Như {@link #current} nhưng ảnh chụp không cũ hơn {@code maxAge}. */
    Optional<Availability> notOlderThan(long performanceId, Duration maxAge) {
        long oldest = System.nanoTime() - maxAge.toNanos();
        Cached hit = snapshots.get(performanceId);
        if (hit == null || hit.readAt() - oldest < 0) {
            hit = snapshots.compute(performanceId, (id, old) ->
                    // Ảnh bắt đầu đọc sau khi request này tới thì đủ mới, kể cả với maxAge = 0.
                    old != null && old.readAt() - oldest >= 0 ? old : read(id));
        }
        return Optional.ofNullable(hit).map(Cached::value);
    }

    private Cached read(long performanceId) {
        long readAt = System.nanoTime();
        var value = new Availability(clock.instant(), inventory.gaAvailability(performanceId), seats.unavailable(performanceId));
        // Không nhớ id bịa ra từ URL, nếu không cache phình vô hạn.
        return value.ga().isEmpty() && plan(performanceId).isEmpty() ? null : new Cached(value, readAt);
    }

    /** Vị trí ghế, không đổi sau khi suất diễn được tạo. */
    SeatPlan plan(long performanceId) {
        SeatPlan known = plans.get(performanceId);
        if (known != null) {
            return known;
        }
        List<SeatRepository.PlacedSeat> layout = seats.layout(performanceId);
        SeatPlan loaded = SeatPlan.of(layout);
        if (!loaded.isEmpty()) {
            plans.put(performanceId, loaded);
        }
        return loaded;
    }
}
