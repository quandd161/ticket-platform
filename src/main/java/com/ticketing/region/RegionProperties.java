package com.ticketing.region;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.ticketing.shared.Ids;

/**
 * @param cell        cụm của app này, 1–255; 0 = chỉ có một vùng
 * @param peers       cụm khác → địa chỉ app của cụm đó <i>trong cùng vùng</i> (có thể là bản sao chỉ đọc)
 * @param token       khoá chung cho {@code /internal/region/**}
 * @param copyTimeout chờ vùng kia nhận dữ liệu tối đa chừng này rồi trả 503
 */
@ConfigurationProperties("ticketing.region")
public record RegionProperties(int cell, Map<Integer, String> peers, String token, Duration copyTimeout) {

    public RegionProperties {
        if (cell < 0 || cell > Ids.MAX_CELL) {
            throw new IllegalArgumentException("ticketing.region.cell must be 0 to " + Ids.MAX_CELL);
        }
        peers = peers == null ? Map.of() : Map.copyOf(peers);
    }

    public boolean enabled() {
        return cell > 0;
    }
}
