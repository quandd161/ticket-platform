package com.ticketing.campaign.internal;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.ticketing.campaign.CampaignApi;
import com.ticketing.campaign.OpenPhases;
import com.ticketing.campaign.SaleClosing;
import com.ticketing.campaign.SaleOpeningChanged;
import com.ticketing.campaign.SalePhase;
import com.ticketing.campaign.SalePhaseLookup;
import com.ticketing.shared.BusinessException;

@Service
class CampaignService implements CampaignApi, SalePhaseLookup, SaleClosing {

    private static final String FOREIGN_KEY_VIOLATION = "23503";
    private static final String EXCLUSION_VIOLATION = "23P01";

    /**
     * Instance và service khác nhớ lịch bán tối đa 5 giây ({@link OpenPhases}). Sửa sát giờ mở hơn mức này thì chúng còn mở bán theo lịch cũ.
     */
    private static final Duration LAST_CHANGE_BEFORE_OPENING = Duration.ofSeconds(10);
    private static final Logger log = LoggerFactory.getLogger(CampaignService.class);

    private final CampaignRepository repo;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final OpenPhases open;

    CampaignService(CampaignRepository repo, ApplicationEventPublisher events, Clock clock) {
        this.repo = repo;
        this.events = events;
        this.clock = clock;
        this.open = new OpenPhases(new OpenPhases.Source() {
            @Override
            public List<SalePhase> phases(long performanceId) {
                return repo.phases(performanceId);
            }

            @Override
            public boolean hasAccess(long salePhaseId, long userId) {
                return repo.hasAccess(salePhaseId, userId);
            }
        });
    }

    /** @param access null nếu {@code phase} là GENERAL */
    SalePhase createPhase(long performanceId, SalePhase phase, CampaignRepository.Access access) {
        requireValid(phase);
        requireOnSale(performanceId);
        long id = saving(performanceId, () -> repo.insertPhase(performanceId, phase, access));
        open.forget(performanceId);
        return new SalePhase(id, phase.kind(), phase.startsAt(), phase.endsAt(), phase.perUserLimit());
    }

    /** Những gì sửa được. Trường của loại đợt khác thì bỏ qua; mã mời, hạn đăng ký và số người trúng bỏ trống là giữ nguyên. */
    record Edit(Instant startsAt, Instant endsAt, int perUserLimit, String accessCode, Instant registrationEndsAt, Integer winnerCount) {
    }

    /** Sửa một đợt chưa mở. Idempotent. */
    @Transactional
    SalePhase updatePhase(long performanceId, long phaseId, Edit edit) {
        var old = repo.lockPhase(phaseId).filter(p -> p.performanceId() == performanceId)
                .orElseThrow(() -> BusinessException.notFound("sale phase", phaseId));
        requireOnSale(performanceId);
        requireNotOpenYet(old.phase());
        var phase = new SalePhase(phaseId, old.phase().kind(), edit.startsAt(), edit.endsAt(), edit.perUserLimit());
        requireValid(phase);
        var access = SaleAccessService.edited(old, edit.startsAt(), edit.accessCode(), edit.registrationEndsAt(), edit.winnerCount());
        saving(performanceId, () -> {
            repo.updatePhase(phase, access);
            return phaseId;
        });
        if (!phase.startsAt().equals(old.phase().startsAt())) {
            events.publishEvent(new SaleOpeningChanged(phaseId, performanceId, phase.startsAt()));
        }
        expireAfterCommit(performanceId);
        log.info("Sale phase {} of performance {} changed from {} to {}", phaseId, performanceId, old.phase(), phase);
        return phase;
    }

    /** Xoá một đợt chưa mở. Không còn đợt đó nữa thì coi như xong, để gửi lại không báo lỗi. */
    @Transactional
    void deletePhase(long performanceId, long phaseId) {
        var old = repo.lockPhase(phaseId).orElse(null);
        if (old == null) {
            return;
        }
        if (old.performanceId() != performanceId) {
            throw BusinessException.notFound("sale phase", phaseId);
        }
        requireNotOpenYet(old.phase());
        if (repo.hasRegistrations(phaseId)) { // xoá thì mất cả danh sách lẫn seed đã cam kết, không ai kiểm tra lại được nữa
            throw new BusinessException(HttpStatus.CONFLICT, "sale-phase-registered", "People already registered for this lottery; move it instead");
        }
        repo.deletePhase(phaseId);
        events.publishEvent(new SaleOpeningChanged(phaseId, performanceId, null));
        expireAfterCommit(performanceId);
        log.info("Sale phase {} of performance {} deleted: {}", phaseId, performanceId, old.phase());
    }

    private void requireNotOpenYet(SalePhase phase) {
        if (!phase.startsAt().isAfter(clock.instant().plus(LAST_CHANGE_BEFORE_OPENING))) {
            throw new BusinessException(HttpStatus.CONFLICT, "sale-phase-started",
                    "This phase opens at " + phase.startsAt() + " and can no longer be changed");
        }
    }

    private void requireOnSale(long performanceId) {
        if (repo.isClosed(performanceId)) {
            throw new BusinessException(HttpStatus.CONFLICT, "sale-closed", "This performance is no longer sold");
        }
    }

    private static void requireValid(SalePhase phase) {
        if (!phase.endsAt().isAfter(phase.startsAt())) {
            throw BusinessException.invalid("endsAt must be after startsAt");
        }
        if (phase.perUserLimit() <= 0) {
            throw BusinessException.invalid("perUserLimit must be > 0");
        }
    }

    private static long saving(long performanceId, LongSupplier write) {
        try {
            return write.getAsLong();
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
    }

    private void expireAfterCommit(long performanceId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                open.expire(performanceId);
            }
        });
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Long> closeSale(long performanceId) {
        var phases = repo.lockPhases(performanceId);
        repo.close(performanceId);
        expireAfterCommit(performanceId);
        return phases;
    }

    @Override
    public List<SalePhase> phases(long performanceId) {
        return repo.phases(performanceId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<PhaseOf> phase(long salePhaseId) {
        // Hỏi sale_closed ở câu riêng, sau khi đã có khoá: gộp vào một câu thì nó đọc trạng thái trước lúc chờ khoá.
        return repo.sharePhase(salePhaseId).filter(p -> !repo.isClosed(p.performanceId()));
    }

    @Override
    public SalePhase openPhase(long performanceId, long userId, Instant at) {
        return open.find(performanceId, userId, at);
    }

    @Override
    public boolean hasAccess(long salePhaseId, long userId) {
        return repo.hasAccess(salePhaseId, userId);
    }
}
