package com.ticketing.campaign;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import com.ticketing.shared.BusinessException;

/** Tìm đợt đang bán, qua cache. Dùng chung cho campaign (đọc DB) và cho service khác (đọc campaign qua HTTP). */
public final class OpenPhases {

    public interface Source {

        List<SalePhase> phases(long performanceId);

        boolean hasAccess(long salePhaseId, long userId);
    }

    private static final Logger log = LoggerFactory.getLogger(OpenPhases.class);

    /**
     * Giờ mở/đóng được so ở mỗi request, nên cache không làm mở bán trễ. Nó chỉ làm instance khác thấy một đợt
     * <i>mới tạo</i> trễ tối đa chừng này.
     */
    private static final long CACHE_NANOS = Duration.ofSeconds(5).toNanos();
    private static final int MAX_CACHED_GRANTS = 200_000;

    private record Cached(List<SalePhase> phases, long loadedAt) {
        boolean fresh() {
            return System.nanoTime() - loadedAt < CACHE_NANOS;
        }
    }

    private record Grant(long phaseId, long userId) {
    }

    private final Source source;
    private final ConcurrentMap<Long, Cached> cache = new ConcurrentHashMap<>();
    /** Quyền mua đã cấp thì không bị thu lại, nên nhớ được lâu. */
    private final Set<Grant> grants = ConcurrentHashMap.newKeySet();

    public OpenPhases(Source source) {
        this.source = source;
    }

    /** @see CampaignApi#openPhase */
    public SalePhase find(long performanceId, long userId, Instant at) {
        List<SalePhase> phases = cachedPhases(performanceId);
        SalePhase open = phases.stream()
                .filter(p -> p.isOpenAt(at))
                .findFirst()
                .orElseThrow(() -> new BusinessException(HttpStatus.FORBIDDEN, "sale-not-open", phases.stream()
                        .map(SalePhase::startsAt).filter(at::isBefore).findFirst()
                        .map(next -> "Sale opens at " + next)
                        .orElse("No sale phase is open")));
        if (open.kind() != SalePhase.Kind.GENERAL && !hasAccess(open.id(), userId)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "sale-access-required", open.kind() == SalePhase.Kind.PRESALE
                    ? "This presale needs an access code" : "This sale is for selected Verified Fans");
        }
        return open;
    }

    public void forget(long performanceId) {
        cache.remove(performanceId);
    }

    /** Lần hỏi sau phải đọc lại. */
    public void expire(long performanceId) {
        cache.computeIfPresent(performanceId, (id, old) -> new Cached(old.phases(), System.nanoTime() - CACHE_NANOS));
    }

    private boolean hasAccess(long phaseId, long userId) {
        Grant grant = new Grant(phaseId, userId);
        if (grants.contains(grant)) {
            return true;
        }
        if (!source.hasAccess(phaseId, userId)) {
            return false; // không nhớ: user có thể nhập mã ngay sau đó
        }
        if (grants.size() >= MAX_CACHED_GRANTS) {
            grants.clear();
        }
        grants.add(grant);
        return true;
    }

    private List<SalePhase> cachedPhases(long performanceId) {
        Cached hit = cache.get(performanceId);
        if (hit == null || !hit.fresh()) {
            // compute: khi cache hết hạn giữa lúc cao tải chỉ một request đi đọc, các request khác chờ nó.
            hit = cache.compute(performanceId, (id, old) -> {
                if (old != null && old.fresh()) {
                    return old;
                }
                List<SalePhase> loaded;
                try {
                    loaded = source.phases(id);
                } catch (RuntimeException e) {
                    if (old == null) {
                        throw e;
                    }
                    log.warn("Cannot refresh sale phases of performance {}, using the previous copy: {}", id, e.toString());
                    return new Cached(old.phases(), System.nanoTime()); // nguồn chết: vẫn bán tiếp theo lịch đã biết
                }
                // Không nhớ kết quả rỗng: id lấy từ URL, nhớ cả id bịa ra thì cache phình vô hạn. Suất diễn vừa bị đóng bán thì nhớ: nó có thật, và
                // đám đông đang chờ mua vẫn còn gọi vào.
                return loaded.isEmpty() && old == null ? null : new Cached(loaded, System.nanoTime());
            });
        }
        return hit == null ? List.of() : hit.phases();
    }
}
