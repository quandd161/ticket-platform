package com.ticketing.catalog.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.zip.CRC32C;
import java.util.zip.GZIPOutputStream;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.catalog.internal.CatalogDtos.Seat;
import com.ticketing.catalog.internal.CatalogDtos.SeatMap;
import com.ticketing.catalog.internal.CatalogDtos.SeatRow;
import com.ticketing.catalog.internal.CatalogDtos.SeatedSection;
import com.ticketing.inventory.InventoryApi;
import com.ticketing.shared.BusinessException;

import tools.jackson.databind.json.JsonMapper;

/**
 * Sơ đồ ghế: nặng (hàng chục nghìn ghế) nhưng không đổi sau khi tạo suất diễn. Body được tạo và nén một lần rồi giữ trong
 * bộ nhớ; client và CDN giữ theo {@code ETag}.
 */
@RestController
class SeatMapController {

    private record Rendered(byte[] plain, byte[] gzip, String etag) {
    }

    private final CatalogRepository repo;
    private final InventoryApi inventory;
    private final JsonMapper json;
    private final ConcurrentMap<Long, Rendered> cache = new ConcurrentHashMap<>();

    SeatMapController(CatalogRepository repo, InventoryApi inventory, JsonMapper json) {
        this.repo = repo;
        this.inventory = inventory;
        this.json = json;
    }

    @GetMapping("/api/performances/{performanceId}/seat-map")
    ResponseEntity<byte[]> seatMap(@PathVariable long performanceId,
            @RequestHeader(name = HttpHeaders.ACCEPT_ENCODING, defaultValue = "") String acceptEncoding) {
        Rendered map = cache.computeIfAbsent(performanceId, this::render); // không có suất diễn → ném 404, không nhớ gì
        var response = ResponseEntity.ok().eTag(map.etag()).varyBy(HttpHeaders.ACCEPT_ENCODING)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePublic()).contentType(MediaType.APPLICATION_JSON);
        // Spring tự trả 304 khi If-None-Match khớp ETag này.
        return acceptEncoding.contains("gzip")
                ? response.header(HttpHeaders.CONTENT_ENCODING, "gzip").body(map.gzip())
                : response.body(map.plain());
    }

    private Rendered render(long performanceId) {
        repo.performance(performanceId).orElseThrow(() -> BusinessException.notFound("performance", performanceId));
        byte[] plain = json.writeValueAsBytes(build(performanceId));
        CRC32C crc = new CRC32C();
        crc.update(plain);
        // Yếu (W/) vì bản nén và không nén dùng chung ETag.
        String etag = "W/\"" + HexFormat.of().toHexDigits(crc.getValue(), 8) + "-" + plain.length + "\"";
        return new Rendered(plain, gzip(plain), etag);
    }

    private SeatMap build(long performanceId) {
        Map<Long, Long> zoneOfSection = inventory.seatedSections(performanceId);
        Map<Long, SeatedSection> sections = new LinkedHashMap<>();
        for (var s : repo.seats(zoneOfSection.keySet())) { // theo khu, hàng, số ghế
            List<SeatRow> rows = sections.computeIfAbsent(s.sectionId(), id -> new SeatedSection(id, s.sectionCode(),
                    s.sectionName(), zoneOfSection.get(id), new ArrayList<>())).rows();
            if (rows.isEmpty() || !rows.getLast().label().equals(s.rowLabel())) {
                rows.add(new SeatRow(s.rowLabel(), s.y(), new ArrayList<>()));
            }
            rows.getLast().seats().add(new Seat(s.seatId(), s.number(), s.x()));
        }
        return new SeatMap(performanceId, repo.priceZones(performanceId), List.copyOf(sections.values()));
    }

    private static byte[] gzip(byte[] plain) {
        var out = new ByteArrayOutputStream(plain.length / 4);
        try (var gz = new GZIPOutputStream(out)) {
            gz.write(plain);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }
}
