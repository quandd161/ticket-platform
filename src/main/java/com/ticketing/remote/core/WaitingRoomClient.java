package com.ticketing.remote.core;

import org.springframework.stereotype.Component;

import com.ticketing.remote.RemoteProperties;
import com.ticketing.remote.ServiceClient;
import com.ticketing.waitingroom.WaitingRoomApi;

import io.micrometer.observation.ObservationRegistry;

import tools.jackson.databind.json.JsonMapper;

@Component
class WaitingRoomClient implements WaitingRoomApi {

    private final ServiceClient queue;

    WaitingRoomClient(RemoteProperties props, JsonMapper json, ObservationRegistry observations) {
        this.queue = new ServiceClient("queue", props.queueUrl(), props, json, observations);
    }

    @Override
    public void close(long performanceId) {
        queue.delete("/internal/waiting-rooms/{id}", performanceId);
    }
}
