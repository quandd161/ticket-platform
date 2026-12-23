package com.ticketing.waitingroom.internal;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.waitingroom.Room;
import com.ticketing.waitingroom.RoomSource;

import jakarta.annotation.PostConstruct;

/** Bản chép trong bộ nhớ của mọi phòng chờ, đọc lại định kỳ. */
@Component
class Rooms {

    private final RoomSource source;
    private volatile Map<Long, Room> byPerformance = Map.of();

    Rooms(RoomSource source) {
        this.source = source;
    }

    /** Nạp trước khi nhận request, để không có lúc nào cổng mở toang. Không nạp được thì app không khởi động. */
    @PostConstruct
    void load() {
        byPerformance = source.all().stream().collect(Collectors.toMap(Room::performanceId, Function.identity()));
    }

    @Scheduled(fixedDelayString = "${ticketing.waiting-room.refresh}")
    void refresh() {
        load(); // lỗi → ném ra, giữ nguyên cấu hình cũ
    }

    boolean has(long performanceId) {
        return byPerformance.containsKey(performanceId);
    }

    Optional<Room> find(long performanceId) {
        return Optional.ofNullable(byPerformance.get(performanceId));
    }

    Collection<Room> all() {
        return byPerformance.values();
    }
}
