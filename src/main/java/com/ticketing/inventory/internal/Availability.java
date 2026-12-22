package com.ticketing.inventory.internal;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import com.ticketing.inventory.GaAvailability;

/** Ảnh chụp kho của một suất diễn. {@code unavailableSeatIds} tăng dần. */
record Availability(Instant asOf, List<GaAvailability> ga, long[] unavailableSeatIds) {

    boolean isFree(long seatId) {
        return Arrays.binarySearch(unavailableSeatIds, seatId) < 0;
    }
}
