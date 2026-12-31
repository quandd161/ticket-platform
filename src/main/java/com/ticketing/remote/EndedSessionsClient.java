package com.ticketing.remote;

import java.time.Instant;
import java.util.Map;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;

import com.ticketing.identity.EndedSessions;

import io.micrometer.observation.ObservationRegistry;

import tools.jackson.databind.json.JsonMapper;

/** Tài khoản nằm ở core. */
@Component
class EndedSessionsClient implements EndedSessions {

    private final ServiceClient core;

    EndedSessionsClient(RemoteProperties props, JsonMapper json, ObservationRegistry observations) {
        this.core = new ServiceClient("core", props.coreUrl(), props, json, observations);
    }

    @Override
    public Map<Long, Integer> endedSince(Instant since) {
        return core.get(new ParameterizedTypeReference<>() { }, "/internal/ended-sessions?since={since}", since);
    }
}
