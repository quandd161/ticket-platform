package com.ticketing.waitingroom.internal;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.region.RunsOnStandby;
import com.ticketing.shared.BusinessException;
import com.ticketing.waitingroom.Room;
import com.ticketing.waitingroom.RoomSource;

import jakarta.annotation.PostConstruct;

/** Bản chép trong bộ nhớ của mọi phòng chờ, đọc lại định kỳ. */
@Component
class Rooms {

    private static final Logger log = LoggerFactory.getLogger(Rooms.class);

    private final RoomSource source;
    /** null = chưa nạp được lần nào. */
    private volatile Map<Long, Room> byPerformance;

    Rooms(RoomSource source) {
        this.source = source;
    }

    /**
     * Nạp trước khi nhận request. Không nạp được (service queue đang chết) thì app vẫn khởi động để làm các việc khác, ví dụ bán vé cho đơn đã
     * trả tiền; riêng đường giữ vé trả 503 tới khi nạp được, để không có lúc nào cổng mở toang.
     */
    @PostConstruct
    void loadAtStartup() {
        try {
            load();
        } catch (RuntimeException e) {
            log.error("Waiting rooms are unknown, holds are refused until they load: {}", e.toString());
        }
    }

    void load() {
        byPerformance = source.all().stream().collect(Collectors.toMap(Room::performanceId, Function.identity()));
    }

    @RunsOnStandby
    @Scheduled(fixedDelayString = "${ticketing.waiting-room.refresh}")
    void refresh() {
        load(); // lỗi → ném ra, giữ nguyên cấu hình cũ
    }

    boolean has(long performanceId) {
        return known().containsKey(performanceId);
    }

    Optional<Room> find(long performanceId) {
        return Optional.ofNullable(known().get(performanceId));
    }

    Collection<Room> all() {
        return known().values();
    }

    private Map<Long, Room> known() {
        Map<Long, Room> rooms = byPerformance;
        if (rooms == null) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "service-unavailable", "The waiting rooms are still loading, retry shortly");
        }
        return rooms;
    }
}
