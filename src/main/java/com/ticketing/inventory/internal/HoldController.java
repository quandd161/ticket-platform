package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.shared.BusinessException;

@RestController
class HoldController {

    private final Holds holds;
    private final SeatHoldService seatHolds;

    HoldController(Holds holds, SeatHoldService seatHolds) {
        this.holds = holds;
        this.seatHolds = seatHolds;
    }

    record BestAvailable(long priceZoneId, int quantity) {
    }

    /** Đúng một trong ba: vé đứng ({@code gaInventoryId} + {@code quantity}), ghế tự chọn, hoặc ghế do hệ thống chọn. */
    record CreateHoldRequest(Long gaInventoryId, Integer quantity, List<Long> seatIds, BestAvailable bestAvailable) {
    }

    record HoldResponse(UUID holdId, String status, Instant expiresAt, Instant serverTime, List<Hold.Item> items) {
        static HoldResponse of(Hold h) {
            return new HoldResponse(h.id(), h.status().name(), h.expiresAt(), Instant.now(), h.items());
        }
    }

    @PostMapping("/api/performances/{performanceId}/holds")
    ResponseEntity<HoldResponse> create(@PathVariable long performanceId,
            @RequestHeader("X-User-Id") long userId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody CreateHoldRequest req) {
        if (Stream.of(req.gaInventoryId(), req.seatIds(), req.bestAvailable()).filter(Objects::nonNull).count() != 1) {
            throw BusinessException.invalid("exactly one of gaInventoryId, seatIds, bestAvailable is required");
        }
        Holds.HoldResult result;
        if (req.seatIds() != null) {
            if (req.seatIds().contains(null)) {
                throw BusinessException.invalid("seatIds contains null");
            }
            result = seatHolds.hold(userId, performanceId, idempotencyKey, req.seatIds());
        } else if (req.bestAvailable() != null) {
            result = seatHolds.holdBestAvailable(userId, performanceId, idempotencyKey, req.bestAvailable().priceZoneId(),
                    req.bestAvailable().quantity());
        } else {
            if (req.quantity() == null) {
                throw BusinessException.invalid("quantity is required");
            }
            result = holds.holdGa(userId, performanceId, idempotencyKey, req.gaInventoryId(), req.quantity());
        }
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(HoldResponse.of(result.hold()));
    }

    @GetMapping("/api/holds/{holdId}")
    HoldResponse get(@PathVariable UUID holdId, @RequestHeader("X-User-Id") long userId) {
        return HoldResponse.of(holds.get(holdId, userId));
    }

    @DeleteMapping("/api/holds/{holdId}")
    ResponseEntity<Void> release(@PathVariable UUID holdId, @RequestHeader("X-User-Id") long userId) {
        holds.release(holdId, userId);
        return ResponseEntity.noContent().build();
    }
}
