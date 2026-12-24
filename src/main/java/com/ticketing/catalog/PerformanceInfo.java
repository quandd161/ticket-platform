package com.ticketing.catalog;

import java.time.Instant;

/** Đủ để gọi tên một suất diễn trong email, và biết nó còn diễn không. */
public record PerformanceInfo(long id, String eventName, String venueName, Instant startsAt, boolean cancelled) {
}
