package com.ticketing.shared;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** Giờ viết cho người đọc (email). Mọi chỗ khác dùng {@link Instant}. */
public final class LocalTimes {

    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("HH:mm 'ngày' dd/MM/yyyy").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private LocalTimes() {
    }

    public static String format(Instant at) {
        return FORMAT.format(at);
    }
}
