package com.ticketing.remote.queue;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.waitingroom.Room;
import com.ticketing.waitingroom.RoomSource;
import com.ticketing.waitingroom.WaitingRoomApi;

@RestController
class QueueEndpoints {

    private final RoomSource rooms;
    private final WaitingRoomApi waitingRooms;

    QueueEndpoints(RoomSource rooms, WaitingRoomApi waitingRooms) {
        this.rooms = rooms;
        this.waitingRooms = waitingRooms;
    }

    @GetMapping("/internal/waiting-rooms")
    List<Room> all() {
        return rooms.all();
    }

    @DeleteMapping("/internal/waiting-rooms/{performanceId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void close(@PathVariable long performanceId) {
        waitingRooms.close(performanceId);
    }
}
