package com.ticketing.inventory.internal;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.ticketing.region.RunsOnStandby;
import com.ticketing.inventory.GaAvailability;
import com.ticketing.shared.BusinessException;

import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.json.JsonMapper;

/**
 * Đẩy thay đổi trạng thái ghế cho người đang xem. Mỗi suất diễn có người xem thì mỗi chu kỳ đọc DB một lần, so với lần
 * trước và gửi phần khác nhau; số truy vấn không phụ thuộc số người xem. Đọc từ DB nên thấy cả thay đổi của instance khác.
 */
@Component
class AvailabilityStream {

    private static final Logger log = LoggerFactory.getLogger(AvailabilityStream.class);
    /** Người xem chậm hơn chừng này thông báo thì bị ngắt; trình duyệt tự nối lại và nhận snapshot mới. */
    private static final int QUEUE_SIZE = 16;
    /** Không có gì để gửi thì vẫn gửi một dòng trống, để phát hiện kết nối đã chết. */
    private static final Duration HEARTBEAT = Duration.ofSeconds(15);
    private static final Duration MAX_CONNECTION = Duration.ofMinutes(30);

    record Snapshot(long version, List<GaAvailability> ga, long[] unavailableSeatIds) {
    }

    /** @param ga null = vé đứng không đổi */
    record Change(long version, long[] taken, long[] freed, List<GaAvailability> ga) {
    }

    private record Message(String event, String json) {
    }

    private static final Message CLOSE = new Message("close", "");

    private final AvailabilityService availability;
    private final SeatProperties props;
    private final JsonMapper json;
    private final Map<Long, Channel> channels = new ConcurrentHashMap<>();
    private final AtomicInteger viewers = new AtomicInteger();
    private volatile boolean closing;

    AvailabilityStream(AvailabilityService availability, SeatProperties props, JsonMapper json, MeterRegistry meters) {
        this.availability = availability;
        this.props = props;
        this.json = json;
        meters.gauge("ticketing.seats.viewers", viewers);
    }

    SseEmitter open(long performanceId) {
        if (viewers.incrementAndGet() > props.maxViewers() || closing) {
            viewers.decrementAndGet();
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "too-many-viewers", "Poll /availability instead");
        }
        Viewer viewer;
        try {
            Availability now = availability.current(performanceId)
                    .orElseThrow(() -> BusinessException.notFound("performance", performanceId));
            viewer = new Viewer();
            Viewer joined = viewer;
            channels.compute(performanceId, (id, old) -> {
                Channel channel = old != null ? old : new Channel(now);
                channel.join(joined);
                return channel;
            });
        } catch (RuntimeException e) {
            viewers.decrementAndGet();
            throw e;
        }
        Thread.ofVirtual().name("seat-viewer").start(() -> {
            try {
                viewer.pump();
            } finally {
                viewers.decrementAndGet();
                channels.computeIfPresent(performanceId, (id, channel) -> channel.leave(viewer) ? null : channel);
            }
        });
        return viewer.emitter;
    }

    @RunsOnStandby
    @Scheduled(fixedDelayString = "${ticketing.inventory.seats.stream-interval}")
    void poll() {
        channels.forEach((performanceId, channel) -> {
            try {
                availability.notOlderThan(performanceId, props.streamInterval().dividedBy(2)).ifPresent(channel::publish);
            } catch (RuntimeException e) {
                log.warn("Cannot refresh the seats of performance {}: {}", performanceId, e.toString());
            }
        });
    }

    /** Trước khi web server chờ các request đang chạy, nếu không nó chờ mãi các kết nối này. */
    @EventListener(ContextClosedEvent.class)
    void close() {
        closing = true;
        channels.values().forEach(Channel::close);
    }

    /** Người xem của một suất diễn. Khoá để snapshot của người mới và thay đổi tiếp theo không hụt nhau. */
    private final class Channel {

        private final Set<Viewer> members = ConcurrentHashMap.newKeySet();
        private Availability last;
        private long version = 1;

        Channel(Availability first) {
            this.last = first;
        }

        synchronized void join(Viewer viewer) {
            viewer.offer(message("snapshot", new Snapshot(version, last.ga(), last.unavailableSeatIds())));
            members.add(viewer);
        }

        /** @return true nếu không còn ai */
        synchronized boolean leave(Viewer viewer) {
            members.remove(viewer);
            return members.isEmpty();
        }

        synchronized void publish(Availability next) {
            if (next.asOf().isBefore(last.asOf())) {
                return;
            }
            long[] taken = LongStream.of(next.unavailableSeatIds()).filter(last::isFree).toArray();
            long[] freed = LongStream.of(last.unavailableSeatIds()).filter(next::isFree).toArray();
            boolean gaChanged = !next.ga().equals(last.ga());
            last = next;
            if (taken.length == 0 && freed.length == 0 && !gaChanged) {
                return;
            }
            Message change = message("change", new Change(++version, taken, freed, gaChanged ? next.ga() : null));
            members.forEach(v -> v.offer(change));
        }

        synchronized void close() {
            members.forEach(Viewer::disconnect);
        }
    }

    private Message message(String event, Object body) {
        return new Message(event, json.writeValueAsString(body)); // một lần cho mọi người xem
    }

    /** Ghi ra mạng ở luồng riêng: một người mạng chậm không làm trễ những người khác. */
    private static final class Viewer {

        private final SseEmitter emitter = new SseEmitter(MAX_CONNECTION.toMillis());
        private final BlockingQueue<Message> queue = new ArrayBlockingQueue<>(QUEUE_SIZE);
        private volatile boolean done;

        Viewer() {
            emitter.onCompletion(this::disconnect);
            emitter.onTimeout(this::disconnect);
            emitter.onError(e -> disconnect());
        }

        void offer(Message message) {
            if (!queue.offer(message)) {
                disconnect();
            }
        }

        void disconnect() {
            done = true;
            queue.clear();
            queue.offer(CLOSE); // đánh thức luồng gửi
        }

        void pump() {
            try {
                while (!done) {
                    Message m = queue.poll(HEARTBEAT.toMillis(), TimeUnit.MILLISECONDS);
                    if (m == null) {
                        emitter.send(SseEmitter.event().comment(""));
                    } else if (m != CLOSE) {
                        emitter.send(SseEmitter.event().name(m.event()).data(m.json()));
                    }
                }
                emitter.complete();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                emitter.completeWithError(e); // client đã ngắt kết nối
            }
        }
    }
}
