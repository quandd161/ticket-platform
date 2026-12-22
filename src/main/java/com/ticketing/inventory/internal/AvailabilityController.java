package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.ticketing.inventory.GaAvailability;
import com.ticketing.shared.BusinessException;

/** Phần động của sơ đồ ghế. Phần tĩnh (vị trí, giá) ở {@code /seat-map} của catalog. */
@RestController
class AvailabilityController {

    private final AvailabilityService availability;
    private final AvailabilityStream stream;
    private final SeatProperties props;

    AvailabilityController(AvailabilityService availability, AvailabilityStream stream, SeatProperties props) {
        this.availability = availability;
        this.stream = stream;
        this.props = props;
    }

    /** @param asOf thời điểm đọc DB, có thể cũ hơn {@code serverTime} một chút */
    record AvailabilityView(Instant serverTime, Instant asOf, List<GaAvailability> ga, long[] unavailableSeatIds) {
    }

    @GetMapping("/api/performances/{performanceId}/availability")
    ResponseEntity<AvailabilityView> availability(@PathVariable long performanceId) {
        var now = availability.current(performanceId)
                .orElseThrow(() -> BusinessException.notFound("performance", performanceId));
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(props.availabilityCache()).cachePublic())
                .body(new AvailabilityView(Instant.now(), now.asOf(), now.ga(), now.unavailableSeatIds()));
    }

    /** Server-Sent Events: một {@code snapshot}, rồi {@code change} mỗi khi có ghế đổi trạng thái. */
    @GetMapping(path = "/api/performances/{performanceId}/availability/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@PathVariable long performanceId) {
        return stream.open(performanceId);
    }
}
