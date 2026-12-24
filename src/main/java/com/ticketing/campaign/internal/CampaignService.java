package com.ticketing.campaign.internal;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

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
import com.ticketing.campaign.SalePhase;
import com.ticketing.campaign.SalePhaseLookup;
import com.ticketing.shared.BusinessException;

@Service
class CampaignService implements CampaignApi, SalePhaseLookup, SaleClosing {

    private static final String FOREIGN_KEY_VIOLATION = "23503";
    private static final String EXCLUSION_VIOLATION = "23P01";

    private final CampaignRepository repo;
    private final OpenPhases open;

    CampaignService(CampaignRepository repo) {
        this.repo = repo;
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
        if (!phase.endsAt().isAfter(phase.startsAt())) {
            throw BusinessException.invalid("endsAt must be after startsAt");
        }
        if (phase.perUserLimit() <= 0) {
            throw BusinessException.invalid("perUserLimit must be > 0");
        }
        if (repo.isClosed(performanceId)) {
            throw new BusinessException(HttpStatus.CONFLICT, "sale-closed", "This performance is no longer sold");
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
        open.forget(performanceId);
        return new SalePhase(id, phase.kind(), phase.startsAt(), phase.endsAt(), phase.perUserLimit());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Long> closeSale(long performanceId) {
        var phases = repo.phases(performanceId).stream().map(SalePhase::id).toList();
        repo.close(performanceId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                open.expire(performanceId);
            }
        });
        return phases;
    }

    @Override
    public List<SalePhase> phases(long performanceId) {
        return repo.phases(performanceId);
    }

    @Override
    public Optional<PhaseOf> phase(long salePhaseId) {
        return repo.performanceOf(salePhaseId).flatMap(perf -> repo.phases(perf).stream().filter(p -> p.id() == salePhaseId).findFirst()
                .map(p -> new PhaseOf(perf, p)));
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
