package com.ticketing.identity.internal;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

import org.springframework.web.method.HandlerMethod;

import com.ticketing.identity.OrganizerLookup.Kind;
import com.ticketing.identity.OrganizerScope;

/** Tìm trên đường dẫn id của thứ có chủ. */
final class OwnedIds {

    static final Map<String, Kind> PATH_VARIABLES = Map.of("eventId", Kind.EVENT, "performanceId", Kind.PERFORMANCE, "priceZoneId", Kind.PRICE_ZONE,
            "organizerId", Kind.ORGANIZER);

    private OwnedIds() {
    }

    static Map<Kind, Long> in(Map<?, ?> pathVariables) {
        Map<Kind, Long> found = new EnumMap<>(Kind.class);
        PATH_VARIABLES.forEach((name, kind) -> {
            if (pathVariables != null && pathVariables.get(name) instanceof String id) {
                found.put(kind, number(id));
            }
        });
        return found;
    }

    /** Spring còn đọc được cả "0x1F" và " 31", nên chỉ nhận dạng thường: đọc khác controller là kiểm tra nhầm thứ. */
    private static long number(String id) {
        if (!id.matches("\\d{1,18}")) {
            throw OrganizerScope.notYours();
        }
        return Long.parseLong(id);
    }

    static boolean asksItself(HandlerMethod method) {
        return Arrays.stream(method.getMethodParameters()).anyMatch(p -> p.getParameterType() == OrganizerScope.class);
    }
}
