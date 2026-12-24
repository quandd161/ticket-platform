package com.ticketing.shared;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

/**
 * UUIDv7 (RFC 9562): 48 bit thời gian ms + ngẫu nhiên → có thứ tự, không phân mảnh B-tree.
 *
 * <p>Khi chạy nhiều vùng (ADR-0024), ID tự nói nó thuộc cụm nào, nên cửa vào chỉ cần nhìn URL là biết gửi đi đâu. UUID đổi sang version 8 (RFC 9562 dành cho
 * định dạng riêng) với 8 bit số cụm ngay sau version: {@code xxxxxxxx-xxxx-8CCx-...}. ID kiểu số: {@code cụm × 10^12 + n}, vẫn nằm gọn trong số
 * nguyên của JavaScript. infra/region/edge.conf.template đọc đúng hai định dạng này.
 */
public final class Ids {

    public static final int MAX_CELL = 255;
    private static final long NUMBERS_PER_CELL = 1_000_000_000_000L;
    private static final SecureRandom RANDOM = new SecureRandom();
    /** 0 = chỉ có một vùng, UUIDv7 bình thường. */
    private static volatile int cell;

    private Ids() {
    }

    public static UUID uuidV7() {
        long millis = System.currentTimeMillis();
        int c = cell;
        long version = c == 0 ? (0x7L << 12) | RANDOM.nextInt(1 << 12) : (0x8L << 12) | ((long) c << 4) | RANDOM.nextInt(1 << 4);
        long msb = (millis << 16) | version;
        long lsb = (RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
        return new UUID(msb, lsb);
    }

    /** Nhỏ hơn mọi UUID tạo từ lúc này trở đi, theo thứ tự của Postgres. Để lọc theo giờ tạo bằng khoá chính. */
    public static UUID firstAt(Instant time) {
        return new UUID(time.toEpochMilli() << 16, 0);
    }

    /** Đặt một lần lúc khởi động. */
    public static void useCell(int number) {
        cell = number;
    }

    /** Số đầu tiên trong dải ID của cụm. */
    public static long firstOf(int cell) {
        return cell * NUMBERS_PER_CELL + 1;
    }

    /** Cụm của một ID kiểu số. 0 = tạo ra từ trước khi có nhiều vùng. */
    public static int cellOf(long id) {
        return (int) (id / NUMBERS_PER_CELL);
    }

    /** @return 0 nếu không phải ID có ghi cụm */
    public static int cellOf(UUID id) {
        return id.version() == 8 ? (int) (id.getMostSignificantBits() >> 4) & 0xFF : 0;
    }
}
