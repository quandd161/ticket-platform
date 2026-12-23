package com.ticketing.waitingroom.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.ticketing.shared.BusinessException;

class RoomsTests {

    private RuntimeException failure = new IllegalStateException("queue is down");
    private final Rooms rooms = new Rooms(() -> {
        if (failure != null) {
            throw failure;
        }
        return List.of();
    });

    @Test
    void startsWithoutTheSourceButRefusesUntilTheRoomsAreKnown() {
        rooms.loadAtStartup();
        assertThatThrownBy(() -> rooms.has(1)).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.status().value()).isEqualTo(503));

        failure = null;
        rooms.refresh();
        assertThat(rooms.has(1)).isFalse();

        failure = new IllegalStateException("down again");
        assertThatThrownBy(rooms::refresh).isSameAs(failure);
        assertThat(rooms.has(1)).as("keeps the last known rooms").isFalse();
    }
}
