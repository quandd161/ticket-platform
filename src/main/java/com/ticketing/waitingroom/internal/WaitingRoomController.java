package com.ticketing.waitingroom.internal;

import java.time.Duration;
import java.time.Instant;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.ForOrganizers;
import com.ticketing.shared.BusinessException;
import com.ticketing.waitingroom.Room;

@RestController
class WaitingRoomController {

    record RoomRequest(Instant opensAt, int admitPerSecond, int maxActive, long passTtlSeconds) {
    }

    private final WaitingRoomService rooms;

    WaitingRoomController(WaitingRoomService rooms) {
        this.rooms = rooms;
    }

    @ForOrganizers
    @PutMapping("/api/admin/performances/{performanceId}/waiting-room")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void save(@PathVariable long performanceId, @RequestBody RoomRequest r) {
        if (r.opensAt() == null) {
            throw BusinessException.invalid("opensAt is required");
        }
        rooms.save(new Room(performanceId, r.opensAt(), r.admitPerSecond(), r.maxActive(), Duration.ofSeconds(r.passTtlSeconds())));
    }

    /** Bỏ phòng chờ: ai cũng mua thẳng được. */
    @ForOrganizers
    @GetMapping("/api/admin/performances/{performanceId}/waiting-room")
    RoomRequest settings(@PathVariable long performanceId) {
        Room r = rooms.room(performanceId);
        return new RoomRequest(r.opensAt(), r.admitPerSecond(), r.maxActive(), r.passTtl().toSeconds());
    }

    @ForOrganizers
    @DeleteMapping("/api/admin/performances/{performanceId}/waiting-room")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long performanceId) {
        rooms.close(performanceId);
    }

    @PostMapping("/api/performances/{performanceId}/queue")
    WaitingRoomService.Position join(@PathVariable long performanceId, @RequestHeader("X-User-Id") long userId) {
        return rooms.join(performanceId, userId);
    }

    @GetMapping("/api/performances/{performanceId}/queue")
    WaitingRoomService.Position position(@PathVariable long performanceId, @RequestHeader("X-User-Id") long userId) {
        return rooms.position(performanceId, userId);
    }

    @GetMapping("/api/performances/{performanceId}/queue/progress")
    ResponseEntity<WaitingRoomService.Progress> progress(@PathVariable long performanceId) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofSeconds(1)).cachePublic())
                .body(rooms.progress(performanceId));
    }
}
