package com.ticketing.remote.queue;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.waitingroom.Room;
import com.ticketing.waitingroom.RoomSource;

@RestController
class QueueEndpoints {

    private final RoomSource rooms;

    QueueEndpoints(RoomSource rooms) {
        this.rooms = rooms;
    }

    @GetMapping("/internal/waiting-rooms")
    List<Room> all() {
        return rooms.all();
    }
}
