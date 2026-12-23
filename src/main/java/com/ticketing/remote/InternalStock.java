package com.ticketing.remote;

import java.util.List;
import java.util.UUID;

import com.ticketing.inventory.SeatPosition;

/** Body của các API nội bộ do inventory phục vụ. */
public final class InternalStock {

    public record Ga(long performanceId, long sectionId, long priceZoneId, int total) {
    }

    public record Seats(long performanceId, long sectionId, long priceZoneId, List<SeatPosition> seats) {
    }

    public record Checkout(long userId, UUID proposedOrderId) {
    }

    private InternalStock() {
    }
}
