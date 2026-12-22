package com.ticketing.waitingroom.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.ticketing.shared.BusinessException;

import jakarta.annotation.PostConstruct;

@Service
class WaitingRoomService {

    private static final Logger log = LoggerFactory.getLogger(WaitingRoomService.class);
    private static final long MIN_POLL_MS = 1_000;
    private static final long MAX_POLL_MS = 30_000;

    enum State {
        /** Chưa tới giờ mở: thứ tự sẽ xếp ngẫu nhiên, nên chưa có số. */
        WAITING_FOR_OPEN,
        WAITING, ADMITTED
    }

    /**
     * @param ticket      số thứ tự, không đổi. Tới lượt khi {@code admitted >= ticket}
     * @param pass        gửi kèm trong header {@code X-Queue-Pass} khi giữ vé
     * @param pollAfterMs hỏi lại sau chừng này
     */
    record Position(State state, Long ticket, Long ahead, Long etaSeconds, String pass, Instant passExpiresAt, Instant opensAt,
            Long pollAfterMs, Instant serverTime) {
    }

    /** Giống nhau với mọi người nên cache/CDN được. */
    record Progress(Instant opensAt, long admitted, int admitPerSecond, Instant serverTime) {
    }

    private final RoomRepository repo;
    private final RedisQueue queue;
    private final QueuePass passes;
    private final Clock clock;
    private volatile Map<Long, Room> rooms = Map.of();
    private final Map<Long, Long> admitted = new ConcurrentHashMap<>();

    WaitingRoomService(RoomRepository repo, RedisQueue queue, QueuePass passes, Clock clock) {
        this.repo = repo;
        this.queue = queue;
        this.passes = passes;
        this.clock = clock;
    }

    /** Nạp trước khi nhận request, để không có lúc nào cổng mở toang. */
    @PostConstruct
    void load() {
        rooms = repo.all().stream().collect(Collectors.toMap(Room::performanceId, Function.identity()));
        admitted.keySet().retainAll(rooms.keySet());
    }

    @Scheduled(fixedDelayString = "${ticketing.waiting-room.refresh}")
    void refresh() {
        load(); // lỗi DB → ném ra, giữ nguyên cấu hình cũ
    }

    void save(Room room) {
        if (room.admitPerSecond() <= 0 || room.maxActive() <= 0 || room.passTtl().toSeconds() <= 0) {
            throw BusinessException.invalid("admitPerSecond, maxActive and passTtlSeconds must be > 0");
        }
        if (!repo.save(room)) {
            throw BusinessException.notFound("performance", room.performanceId());
        }
        load();
    }

    void delete(long performanceId) {
        repo.delete(performanceId);
        load();
    }

    /** Suất diễn không có phòng chờ thì ai cũng được vào. */
    boolean mayEnter(long performanceId, long userId, String pass) {
        return !rooms.containsKey(performanceId) || passes.isValid(pass, performanceId, userId, clock.instant());
    }

    Position join(long performanceId, long userId) {
        Room room = room(performanceId);
        return position(room, userId, queue.join(room, userId));
    }

    Position position(long performanceId, long userId) {
        Room room = room(performanceId);
        return position(room, userId, queue.find(performanceId, userId));
    }

    private Position position(Room room, long userId, RedisQueue.Entry e) {
        Instant now = Instant.ofEpochMilli(e.nowMs());
        return switch (e.state()) {
            case ABSENT -> throw BusinessException.notFound("queue entry of user", userId);
            case ADMITTED -> new Position(State.ADMITTED, null, 0L, 0L, passes.issue(room.performanceId(), userId, e.value()),
                    Instant.ofEpochMilli(e.value()), room.opensAt(), null, now);
            case WAITING -> {
                if (now.isBefore(room.opensAt())) {
                    // Rải lượt hỏi lại ra 5 giây sau giờ mở, để không phải tất cả cùng hỏi một lúc.
                    long wait = Duration.between(now, room.opensAt()).toMillis() + ThreadLocalRandom.current().nextLong(5_000);
                    yield new Position(State.WAITING_FOR_OPEN, null, null, null, null, null, room.opensAt(),
                            Math.min(wait, MAX_POLL_MS), now);
                }
                long done = admitted.getOrDefault(room.performanceId(), 0L);
                long ahead = Math.max(0, e.value() - done - 1);
                long etaMs = 1000 * ahead / room.admitPerSecond();
                yield new Position(State.WAITING, e.value(), ahead, etaMs / 1000, null, null, room.opensAt(),
                        Math.clamp(etaMs / 4, MIN_POLL_MS, MAX_POLL_MS), now);
            }
        };
    }

    Progress progress(long performanceId) {
        Room room = room(performanceId);
        return new Progress(room.opensAt(), admitted.getOrDefault(performanceId, 0L), room.admitPerSecond(), clock.instant());
    }

    private Room room(long performanceId) {
        return Optional.ofNullable(rooms.get(performanceId))
                .orElseThrow(() -> BusinessException.notFound("waiting room for performance", performanceId));
    }

    @Scheduled(fixedDelayString = "${ticketing.waiting-room.tick}")
    void admit() {
        for (Room room : rooms.values()) {
            try {
                admitted.put(room.performanceId(), queue.admit(room));
            } catch (RuntimeException e) {
                log.warn("Cannot admit users of performance {}: {}", room.performanceId(), e.toString());
            }
        }
    }
}
