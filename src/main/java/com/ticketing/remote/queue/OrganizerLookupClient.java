package com.ticketing.remote.queue;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.ticketing.identity.OrganizerLookup;
import com.ticketing.remote.RemoteProperties;
import com.ticketing.remote.ServiceClient;

import io.micrometer.observation.ObservationRegistry;

import tools.jackson.databind.json.JsonMapper;

/** Sự kiện nằm ở core. Core không trả lời thì ban tổ chức nhận 503; admin không cần hỏi nên vẫn sửa được phòng chờ. */
@Component
class OrganizerLookupClient implements OrganizerLookup {

    private record Answer(Long organizerId) {
    }

    private final ServiceClient core;

    OrganizerLookupClient(RemoteProperties props, JsonMapper json, ObservationRegistry observations) {
        this.core = new ServiceClient("core", props.coreUrl(), props, json, observations);
    }

    @Override
    public Optional<Long> organizerOf(Kind kind, long id) {
        return Optional.ofNullable(core.get(Answer.class, "/internal/organizer-of/{kind}/{id}", kind, id).organizerId());
    }
}
