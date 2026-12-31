package com.ticketing.identity.internal;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class TotpTests {

    private static final byte[] SECRET = "12345678901234567890".getBytes(US_ASCII);

    /** Phụ lục B của RFC 6238 (SHA-1), lấy 6 số cuối: ứng dụng nào làm đúng chuẩn cũng ra các số này. */
    @Test
    void matchesTheStandard() {
        long[] seconds = { 59, 1111111109, 1111111111, 1234567890, 2000000000, 20000000000L };
        String[] codes = { "287082", "081804", "050471", "005924", "279037", "353130" };
        for (int i = 0; i < seconds.length; i++) {
            assertThat(Totp.code(SECRET, Totp.step(Instant.ofEpochSecond(seconds[i])))).isEqualTo(codes[i]);
        }
    }

    @Test
    void toleratesOneStepOfClockDrift() {
        Instant now = Instant.ofEpochSecond(1_800_000_015);
        long step = Totp.step(now);
        for (int off = -3; off <= 3; off++) {
            assertThat(Totp.match(SECRET, Totp.code(SECRET, step + off), now).isPresent()).as("lệch %d bước", off).isEqualTo(Math.abs(off) <= 1);
        }
        assertThat(Totp.match(SECRET, "", now)).isEmpty();
    }

    /** Ví dụ trong RFC 4648, bỏ dấu =. */
    @Test
    void writesBase32() {
        String[] expected = { "", "MY", "MZXQ", "MZXW6", "MZXW6YQ", "MZXW6YTB", "MZXW6YTBOI" };
        for (int i = 0; i < expected.length; i++) {
            assertThat(Totp.base32("foobar".substring(0, i).getBytes(US_ASCII))).isEqualTo(expected[i]);
        }
        assertThat(Totp.base32(SECRET)).isEqualTo("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ");
    }
}
