package com.ticketing.ticketing.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.ticketing.internal.TicketRepository.CheckIn;
import com.ticketing.ticketing.internal.TicketRepository.GateTicket;
import com.ticketing.ticketing.internal.TicketRepository.Incident;

import io.micrometer.core.instrument.MeterRegistry;

/** Soát vé (ADR-0018): một lượt quét online là một lô có một phần tử, máy offline đồng bộ là một lô lớn. Cùng một đường xử lý. */
@Service
class GateService {

    private static final Logger log = LoggerFactory.getLogger(GateService.class);

    enum Result {
        ACCEPTED, ALREADY_USED, REVOKED, WRONG_PERFORMANCE,
        /** Chữ ký đúng nhưng không có vé này trong DB. */
        UNKNOWN_TICKET, INVALID_QR
    }

    /**
     * @param scanId   do máy quét sinh, giữ nguyên khi gửi lại
     * @param admitted máy quét đang offline và đã cho người này vào
     */
    record Scan(UUID scanId, String qr, Instant scannedAt, boolean admitted) {
    }

    /** @param usedAt, usedBy lượt quét đã dùng vé, khi {@code ALREADY_USED} */
    record Outcome(UUID scanId, Result result, UUID ticketId, Long priceZoneId, Long seatId, Instant usedAt, String usedBy) {
    }

    /**
     * Đủ để soát vé khi mất mạng. Máy quét tải lại vài giây một lần, nên thường chỉ có phần mới.
     *
     * @param complete         có đủ từ đầu; không thì chỉ là phần thêm vào kể từ {@code since}, có thể trùng với lần trước
     * @param cursor           gửi lại ở lần sau
     * @param revokedTicketIds bị thu hồi, hoặc đã đổi chủ
     */
    record Bundle(long performanceId, Instant asOf, boolean complete, String cursor, List<TicketSigner.VerificationKey> keys,
            List<UUID> revokedTicketIds, List<UsedAt> used) {
    }

    /** Gom theo cổng cho gọn: một suất diễn có hàng chục nghìn vé. @param at epoch millis, cùng thứ tự với {@code ticketIds} */
    record UsedAt(String by, List<UUID> ticketIds, List<Long> at) {
    }

    private final TicketRepository repo;
    private final TicketSigner signer;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    GateService(TicketRepository repo, TicketSigner signer, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.signer = signer;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    Bundle bundle(long performanceId, String since) {
        String cursor = repo.gateCursor(); // lấy trước khi đọc vé, để vé đổi ở giữa hai câu còn nằm trong lần sau
        Long from = sinceXid(since, cursor);
        List<UUID> revoked = new ArrayList<>();
        Map<String, UsedAt> used = new LinkedHashMap<>();
        for (var t : repo.closed(performanceId, from)) {
            if (t.checkedInAt() == null) {
                revoked.add(t.id());
            } else {
                var gate = used.computeIfAbsent(t.checkedInBy(), by -> new UsedAt(by, new ArrayList<>(), new ArrayList<>()));
                gate.ticketIds().add(t.id());
                gate.at().add(t.checkedInAt().toEpochMilli());
            }
        }
        return new Bundle(performanceId, clock.instant(), from == null, cursor, signer.verificationKeys(), revoked, List.copyOf(used.values()));
    }

    /** @return null nếu phải trả lại từ đầu: chưa có mốc, mốc của một DB khác (đã chuyển máy chủ, đã khôi phục từ bản lưu), hoặc mốc hỏng */
    static Long sinceXid(String since, String now) {
        if (since == null || !since.matches("[0-9A-F]{8}-\\d{1,18}") || !since.regionMatches(0, now, 0, 9)) {
            return null;
        }
        long xid = Long.parseLong(since.substring(9));
        return xid <= Long.parseLong(now.substring(9)) ? xid : null;
    }

    /** Idempotent theo {@code scanId}: máy quét mất câu trả lời thì gửi lại và vẫn nhận ACCEPTED, không phải "vé đã dùng". */
    List<Outcome> checkIn(long performanceId, String device, List<Scan> scans) {
        Map<UUID, Optional<TicketSigner.Content>> contents = new HashMap<>();
        for (Scan s : scans) {
            contents.computeIfAbsent(s.scanId(), id -> signer.verify(s.qr())); // ngoài transaction: chỉ tốn CPU
        }
        List<UUID> ids = contents.values().stream().flatMap(Optional::stream).filter(c -> c.performanceId() == performanceId)
                .map(TicketSigner.Content::ticketId).distinct().toList();
        Map<UUID, Outcome> outcomes = ids.isEmpty() ? decide(performanceId, device, scans, contents, List.of())
                : tx.execute(status -> decide(performanceId, device, scans, contents, repo.lockForCheckIn(ids)));
        for (Outcome o : outcomes.values()) {
            meters.counter("ticketing.check-ins", "result", o.result().name()).increment();
        }
        return scans.stream().map(s -> outcomes.get(s.scanId())).toList();
    }

    private Map<UUID, Outcome> decide(long performanceId, String device, List<Scan> scans, Map<UUID, Optional<TicketSigner.Content>> contents,
            List<GateTicket> locked) {
        Map<UUID, GateTicket> tickets = new HashMap<>();
        locked.forEach(t -> tickets.put(t.id(), t));
        Instant now = clock.instant();
        Map<UUID, Outcome> outcomes = new HashMap<>();
        List<CheckIn> used = new ArrayList<>();
        List<Incident> incidents = new ArrayList<>();
        // Trong một lô, lượt quét sớm hơn được tính là lượt vào cửa.
        for (Scan s : scans.stream().sorted(Comparator.comparing(s -> at(s, now))).toList()) {
            var content = contents.get(s.scanId());
            GateTicket t = content.map(c -> tickets.get(c.ticketId())).orElse(null);
            Result result = content.isEmpty() ? Result.INVALID_QR
                    : content.get().performanceId() != performanceId ? Result.WRONG_PERFORMANCE
                    : t == null ? Result.UNKNOWN_TICKET
                    : switch (t.status()) {
                        case "ISSUED" -> Result.ACCEPTED;
                        case "VOID", "REISSUED" -> Result.REVOKED;
                        default -> t.scanId().equals(s.scanId()) ? Result.ACCEPTED : Result.ALREADY_USED;
                    };
            if (result == Result.ACCEPTED && t.status().equals("ISSUED")) {
                used.add(new CheckIn(t.id(), s.scanId(), at(s, now)));
                tickets.put(t.id(), new GateTicket(t.id(), t.performanceId(), "CHECKED_IN", s.scanId(), at(s, now), device));
            }
            if (s.admitted() && (result == Result.ALREADY_USED || result == Result.REVOKED)) {
                incidents.add(new Incident(s.scanId(), t.id(), result.name(), at(s, now)));
            } else if (s.admitted() && result != Result.ACCEPTED) {
                log.error("Offline gate {} let in a bad ticket: scan {} is {}", device, s.scanId(), result); // máy hỏng, hoặc bị can thiệp
            }
            boolean seen = result == Result.ALREADY_USED;
            outcomes.put(s.scanId(), new Outcome(s.scanId(), result, content.map(TicketSigner.Content::ticketId).orElse(null),
                    content.map(TicketSigner.Content::priceZoneId).orElse(null), content.map(TicketSigner.Content::seatId).orElse(null),
                    seen ? t.checkedInAt() : null, seen ? t.checkedInBy() : null));
        }
        if (!used.isEmpty()) {
            repo.checkIn(used, device);
        }
        if (!incidents.isEmpty()) {
            int fresh = repo.recordIncidents(incidents, performanceId, device);
            meters.counter("ticketing.gate-incidents").increment(fresh);
        }
        return outcomes;
    }

    /** Giờ của máy quét chỉ dùng cho lượt offline, và không được ở tương lai. */
    private static Instant at(Scan s, Instant now) {
        return !s.admitted() || s.scannedAt() == null || s.scannedAt().isAfter(now) ? now : s.scannedAt();
    }
}
