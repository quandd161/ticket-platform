package com.ticketing.identity.internal;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ticketing.identity.EndedSessions;
import com.ticketing.region.Peers;
import com.ticketing.region.RunsOnStandby;

/**
 * Những tài khoản vừa bị kết thúc phiên, chép vào bộ nhớ mỗi vài giây: kiểm tra token vẫn không tốn lượt DB nào. Chỉ cần nhớ các tài khoản trong một đời token; cũ hơn thì
 * token của họ đã tự hết hạn.
 *
 * <p>Không đọc được thì dùng bản cũ và vẫn cho token qua: thà một token bị thu hồi sống thêm vài giây còn hơn khoá mọi người ở ngoài.
 */
@Component
class EndedSessionCache {

    private static final Logger log = LoggerFactory.getLogger(EndedSessionCache.class);
    /** Đồng hồ các máy lệch nhau. */
    private static final Duration MARGIN = Duration.ofMinutes(5);
    private static final int HERE = 0;

    private final ObjectProvider<EndedSessions> source;
    private final Peers peers;
    private final IdentityProperties props;
    private final Clock clock;
    /** Theo cụm: một cụm không trả lời thì các cụm khác vẫn được cập nhật. */
    private final Map<Integer, Map<Long, Integer>> oldestUsable = new ConcurrentHashMap<>();
    private final Set<Integer> failing = new HashSet<>();

    EndedSessionCache(ObjectProvider<EndedSessions> source, Peers peers, IdentityProperties props, Clock clock) {
        this.source = source;
        this.peers = peers;
        this.props = props;
        this.clock = clock;
    }

    boolean ended(Tokens.Identity who) {
        for (var cell : oldestUsable.values()) {
            Integer oldest = cell.get(who.userId());
            if (oldest != null && who.generation() < oldest) {
                return true;
            }
        }
        return false;
    }

    @RunsOnStandby
    @Scheduled(fixedDelayString = "${ticketing.identity.ended-sessions-refresh}")
    synchronized void refresh() {
        Instant since = clock.instant().minus(props.tokenTtl()).minus(MARGIN);
        EndedSessions here = source.getIfAvailable(); // service dashboard không có
        if (here != null) {
            load(HERE, () -> here.endedSince(since));
        }
        for (int cell : peers.cells()) {
            load(cell, () -> peers.of(cell).get().uri(PeerAccounts.ENDED + "?since={since}", since).retrieve()
                    .body(new ParameterizedTypeReference<Map<Long, Integer>>() { }));
        }
    }

    private void load(int cell, java.util.function.Supplier<Map<Long, Integer>> read) {
        try {
            oldestUsable.put(cell, Map.copyOf(read.get()));
            failing.remove(cell);
        } catch (RuntimeException e) {
            if (failing.add(cell)) {
                log.warn("Ended sessions of cell {} are not up to date: {}", cell, e.toString());
            }
        }
    }
}
