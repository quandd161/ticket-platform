package com.ticketing.catalog;

import java.time.Instant;

public record PriceChange(long priceZoneId, Instant effectiveAt, long price, String reason) {
}
