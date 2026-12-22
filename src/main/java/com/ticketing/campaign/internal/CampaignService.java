package com.ticketing.campaign.internal;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.Quota;
import com.ticketing.campaign.SalePhase;
import com.ticketing.shared.BusinessException;

@Service
class CampaignService implements CampaignApi {

    /**
     * Giờ mở/đóng được so ở mỗi request, nên cache không làm mở bán trễ. Nó chỉ làm instance khác thấy một đợt
     * <i>mới tạo</i> trễ tối đa chừng này.
     */
    private static final long CACHE_NANOS = Duration.ofSeconds(5).toNanos();

    private static final String FOREIGN_KEY_VIOLATION = "23503";
    private static final String EXCLUSION_VIOLATION = "23P01";

    private record Cached(List<SalePhase> phases, long loadedAt) {
        boolean fresh() {
            return System.nanoTime() - loadedAt < CACHE_NANOS;
        }
    }

    private record Grant(long phaseId, long userId) {
    }

    private static final int MAX_CACHED_GRANTS = 200_000;

    private final CampaignRepository repo;
    /** Quyền mua đã cấp thì không bị thu lại, nên nhớ được lâu. */
    private final Set<Grant> grants = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<Long, Cached> cache = new ConcurrentHashMap<>();

    CampaignService(CampaignRepository repo) {
        this.repo = repo;
    }

    /** @param access null nếu {@code phase} là GENERAL */
    SalePhase createPhase(long performanceId, SalePhase phase, CampaignRepository.Access access) {
        if (!phase.endsAt().isAfter(phase.startsAt())) {
            throw BusinessException.invalid("endsAt must be after startsAt");
        }
        if (phase.perUserLimit() <= 0) {
            throw BusinessException.invalid("perUserLimit must be > 0");
        }
        long id;
        try {
            id = repo.insertPhase(performanceId, phase, access);
        } catch (DataIntegrityViolationException e) {
            String state = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
            if (FOREIGN_KEY_VIOLATION.equals(state)) {
                throw BusinessException.notFound("performance", performanceId);
            }
            if (EXCLUSION_VIOLATION.equals(state)) {
                throw new BusinessException(HttpStatus.CONFLICT, "sale-phase-overlap",
                        "Another phase of this performance overlaps this time range");
            }
            throw e;
        }
        cache.remove(performanceId);
        return new SalePhase(id, phase.kind(), phase.startsAt(), phase.endsAt(), phase.perUserLimit());
    }

    @Override
    public List<SalePhase> phases(long performanceId) {
        return repo.phases(performanceId);
    }

    @Override
    public SalePhase openPhase(long performanceId, long userId, Instant at) {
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

    private boolean hasAccess(long phaseId, long userId) {
        Grant grant = new Grant(phaseId, userId);
        if (grants.contains(grant)) {
            return true;
        }
        if (!repo.hasAccess(phaseId, userId)) {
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
            // compute: khi cache hết hạn giữa lúc cao tải chỉ một request đọc DB, các request khác chờ nó.
            hit = cache.compute(performanceId, (id, old) -> {
                if (old != null && old.fresh()) {
                    return old;
                }
                List<SalePhase> loaded = repo.phases(id);
                // Không nhớ kết quả rỗng: id lấy từ URL, nhớ cả id bịa ra thì cache phình vô hạn.
                return loaded.isEmpty() ? null : new Cached(loaded, System.nanoTime());
            });
        }
        return hit == null ? List.of() : hit.phases();
    }

    @Override
    public boolean tryAcquire(Collection<Quota> quotas) {
        if (quotas.isEmpty()) {
            return true;
        }
        record Key(long userId, long salePhaseId) {
        }
        long expected = quotas.stream().map(q -> new Key(q.userId(), q.salePhaseId())).distinct().count();
        return repo.acquire(quotas) == expected;
    }

    @Override
    public void giveBack(Collection<Quota> quotas) {
        if (!quotas.isEmpty()) {
            repo.giveBack(quotas);
        }
    }
}
