package com.ticketing.waitingroom.internal;

import java.time.Duration;
import java.time.Instant;

/**
 * @param admitPerSecond tốc độ cho vào của cả hệ thống, không phải của từng instance
 * @param maxActive      số người có pass còn hạn cùng lúc
 */
record Room(long performanceId, Instant opensAt, int admitPerSecond, int maxActive, Duration passTtl) {
}
