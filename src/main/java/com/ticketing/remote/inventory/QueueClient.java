package com.ticketing.remote.inventory;

import java.util.List;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;

import com.ticketing.remote.RemoteProperties;
import com.ticketing.remote.ServiceClient;
import com.ticketing.waitingroom.Room;
import com.ticketing.waitingroom.RoomSource;

import io.micrometer.observation.ObservationRegistry;

import tools.jackson.databind.json.JsonMapper;

@Component
class QueueClient implements RoomSource {

    private final ServiceClient queue;

    QueueClient(RemoteProperties props, JsonMapper json, ObservationRegistry observations) {
        this.queue = new ServiceClient("queue", props.queueUrl(), props, json, observations);
    }

    @Override
    public List<Room> all() {
        return queue.get(new ParameterizedTypeReference<>() { }, "/internal/waiting-rooms");
    }
}
