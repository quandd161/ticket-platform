package com.ticketing.campaign.internal;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

    /** Sửa một đợt chưa mở; đợt đã mở (hoặc mở trong vài giây nữa) thì chỉ đổi được giờ đóng. Idempotent. */
    @Transactional
    SalePhase updatePhase(long performanceId, long phaseId, Edit edit) {
        var old = repo.lockPhase(phaseId).filter(p -> p.performanceId() == performanceId)
                .orElseThrow(() -> BusinessException.notFound("sale phase", phaseId));
        requireOnSale(performanceId);
        if (isOpening(old.phase())) {
            return changeEnd(old, edit);
        }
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

    /**
     * Kết thúc sớm hoặc kéo dài. Giờ đóng đã qua nghĩa là đóng ngay bây giờ. Đợt đã đóng thì không mở lại: người ta đã được báo là hết bán, và đợt
     * sau có thể đang chờ. Vé đang giữ và đơn đang trả tiền không bị ảnh hưởng.
     */
    private SalePhase changeEnd(CampaignRepository.Locked old, Edit edit) {
        SalePhase was = old.phase();
        var access = SaleAccessService.edited(old, was.startsAt(), edit.accessCode(), edit.registrationEndsAt(), edit.winnerCount());
        if (!same(edit.startsAt(), was.startsAt()) || edit.perUserLimit() != was.perUserLimit() || !access.equals(old.access())) {
            throw started(was);
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant end = edit.endsAt().isBefore(now) ? now : edit.endsAt();
        boolean over = !was.endsAt().isAfter(now);
        if (same(end, was.endsAt()) || over && end.equals(now)) {
            return was;
        }
        if (over) {
            throw new BusinessException(HttpStatus.CONFLICT, "sale-phase-ended", "This phase ended at " + was.endsAt() + "; create a new one instead");
        }
        var phase = new SalePhase(was.id(), was.kind(), was.startsAt(), end, was.perUserLimit());
        requireValid(phase);
        saving(old.performanceId(), () -> {
            repo.changeEnd(was.id(), end);
            return was.id();
        });
        expireAfterCommit(old.performanceId());
        log.info("Sale phase {} of performance {} now ends at {} instead of {}", was.id(), old.performanceId(), end, was.endsAt());
        return phase;
    }

    /** Postgres làm tròn tới micro giây, trình duyệt tới mili giây. */
    private static boolean same(Instant a, Instant b) {
        return Duration.between(a, b).abs().toMillis() < 1;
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
        if (isOpening(old.phase())) {
            throw started(old.phase());
        }
        if (repo.hasRegistrations(phaseId)) { // xoá thì mất cả danh sách lẫn seed đã cam kết, không ai kiểm tra lại được nữa
            throw new BusinessException(HttpStatus.CONFLICT, "sale-phase-registered", "People already registered for this lottery; move it instead");
        }
        repo.deletePhase(phaseId);
        events.publishEvent(new SaleOpeningChanged(phaseId, performanceId, null));
        expireAfterCommit(performanceId);
        log.info("Sale phase {} of performance {} deleted: {}", phaseId, performanceId, old.phase());
    }

    private boolean isOpening(SalePhase phase) {
        return !phase.startsAt().isAfter(clock.instant().plus(LAST_CHANGE_BEFORE_OPENING));
    }

    private static BusinessException started(SalePhase phase) {
        return new BusinessException(HttpStatus.CONFLICT, "sale-phase-started",
                "This phase opens at " + phase.startsAt() + "; only its end can still be changed");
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
