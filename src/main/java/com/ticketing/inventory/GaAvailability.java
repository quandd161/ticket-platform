package com.ticketing.inventory;

public record GaAvailability(long gaInventoryId, long sectionId, long priceZoneId, int total, int available) {
}
