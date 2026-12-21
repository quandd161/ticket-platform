package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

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

    private final HoldService holds;

    HoldController(HoldService holds) {
        this.holds = holds;
    }

    record CreateHoldRequest(Long gaInventoryId, int quantity, List<Long> seatIds) {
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
        if (req.seatIds() != null && !req.seatIds().isEmpty()) {
            throw new BusinessException(HttpStatus.NOT_IMPLEMENTED, "not-implemented", "Seated holds arrive in P3");
        }
        if (req.gaInventoryId() == null) {
            throw BusinessException.invalid("gaInventoryId is required");
        }
        var result = holds.holdGa(userId, performanceId, idempotencyKey, req.gaInventoryId(), req.quantity());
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
