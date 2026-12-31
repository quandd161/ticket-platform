package com.ticketing.waitingroom.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.ticketing.shared.BusinessException;
import com.ticketing.waitingroom.Room;
import com.ticketing.waitingroom.WaitingRoomApi;


@Service
class WaitingRoomService implements WaitingRoomApi {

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

    /**
     * Giống nhau với mọi người nên gateway/CDN cache được. Client có số thứ tự rồi thì chỉ hỏi cái này, cách nhau một phần tư thời gian còn
     * phải chờ ({@code (ticket - admitted) / admitPerSecond / 4}), trong khoảng 1–30 giây.
     */
    record Progress(Instant opensAt, long admitted, int admitPerSecond, Instant serverTime) {
    }

    private final RoomRepository repo;
    private final Rooms rooms;
    private final RedisQueue queue;
    private final QueuePass passes;
    private final Clock clock;
    private final int asksPerSecond;
    private final Map<Long, Long> admitted = new ConcurrentHashMap<>();

    WaitingRoomService(RoomRepository repo, Rooms rooms, RedisQueue queue, QueuePass passes, Clock clock,
            WaitingRoomProperties props) {
        this.repo = repo;
        this.rooms = rooms;
        this.queue = queue;
        this.passes = passes;
        this.clock = clock;
        this.asksPerSecond = props.asksPerSecond();
    }

    void save(Room room) {
        if (room.admitPerSecond() <= 0 || room.maxActive() <= 0 || room.passTtl().toSeconds() <= 0) {
            throw BusinessException.invalid("admitPerSecond, maxActive and passTtlSeconds must be > 0");
        }
        if (!repo.save(room)) {
            throw BusinessException.notFound("performance", room.performanceId());
        }
        rooms.load();
    }

    @Override
    public void close(long performanceId) {
        repo.delete(performanceId);
        rooms.load();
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
                    yield new Position(State.WAITING_FOR_OPEN, null, null, null, null, null, room.opensAt(),
                            askAgainAfterMs(room, e, Duration.between(now, room.opensAt()).toMillis()), now);
                }
                long done = admitted.getOrDefault(room.performanceId(), 0L);
                long ahead = Math.max(0, e.value() - done - 1);
                long etaMs = 1000 * ahead / room.admitPerSecond();
                yield new Position(State.WAITING, e.value(), ahead, etaMs / 1000, null, null, room.opensAt(),
                        Math.clamp(etaMs / 4, MIN_POLL_MS, MAX_POLL_MS), now);
            }
        };
    }

    /**
     * Sau giờ mở ai cũng phải hỏi một lần để biết số thứ tự; cùng hỏi một lúc thì service nghẽn. Hẹn theo chỗ đang đứng trong hàng: tốc độ hỏi
     * đều, và người đứng đầu hỏi trước nên không ai tới lượt mà chưa biết (tốc độ hỏi không thấp hơn tốc độ cho vào). Hàng còn dài ra
     * thì chỗ đứng cũng đổi, nên phải hỏi lại trước đó; hàng càng dài thì hỏi càng thưa.
     */
    private long askAgainAfterMs(Room room, RedisQueue.Entry e, long untilOpenMs) {
        long perSecond = Math.max(asksPerSecond, room.admitPerSecond());
        long atMost = Math.max(MAX_POLL_MS, 1000 * e.waiting() / perSecond);
        return untilOpenMs > atMost ? atMost : untilOpenMs + 1000 * e.value() / perSecond;
    }

    Progress progress(long performanceId) {
        Room room = room(performanceId);
        return new Progress(room.opensAt(), admitted.getOrDefault(performanceId, 0L), room.admitPerSecond(), clock.instant());
    }

    Room room(long performanceId) {
        return rooms.find(performanceId)
                .orElseThrow(() -> BusinessException.notFound("waiting room for performance", performanceId));
    }

    @Scheduled(fixedDelayString = "${ticketing.waiting-room.tick}")
    void admit() {
        admitted.keySet().removeIf(id -> !rooms.has(id));
        for (Room room : rooms.all()) {
            try {
                admitted.put(room.performanceId(), queue.admit(room));
            } catch (RuntimeException e) {
                log.warn("Cannot admit users of performance {}: {}", room.performanceId(), e.toString());
            }
        }
    }
}
