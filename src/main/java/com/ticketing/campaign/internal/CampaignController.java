package com.ticketing.campaign.internal;

import java.time.Instant;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.campaign.SalePhase;
import com.ticketing.identity.ForOrganizers;
import com.ticketing.shared.BusinessException;

/** Admin (P1 chưa có auth). Đọc đợt bán: xem GET /api/performances/{id}. */
@RestController
class CampaignController {

    private final CampaignService campaign;

    CampaignController(CampaignService campaign) {
        this.campaign = campaign;
    }

    /**
     * @param kind               bỏ trống = GENERAL
     * @param accessCode         chỉ PRESALE
     * @param registrationEndsAt chỉ VERIFIED_FAN, trước {@code startsAt}
     * @param winnerCount        chỉ VERIFIED_FAN
     */
    record CreateSalePhase(SalePhase.Kind kind, Instant startsAt, Instant endsAt, int perUserLimit, String accessCode,
            Instant registrationEndsAt, Integer winnerCount) {
    }

    @ForOrganizers
    @PostMapping("/api/admin/performances/{performanceId}/sale-phases")
    @ResponseStatus(HttpStatus.CREATED)
    SalePhase create(@PathVariable long performanceId, @RequestBody CreateSalePhase req) {
        if (req.startsAt() == null || req.endsAt() == null) {
            throw BusinessException.invalid("startsAt and endsAt are required");
        }
        var kind = req.kind() == null ? SalePhase.Kind.GENERAL : req.kind();
        return campaign.createPhase(performanceId,
                new SalePhase(0, kind, req.startsAt(), req.endsAt(), req.perUserLimit()), switch (kind) {
                    case GENERAL -> null;
                    case PRESALE -> SaleAccessService.presale(req.accessCode());
                    case VERIFIED_FAN -> SaleAccessService.lottery(req.registrationEndsAt(), req.startsAt(), req.winnerCount());
                });
    }

    /** Loại đợt không đổi được: xoá đi rồi tạo lại. Đợt đã mở thì chỉ đổi được {@code endsAt}, giờ đã qua là đóng ngay. */
    @ForOrganizers
    @PutMapping("/api/admin/performances/{performanceId}/sale-phases/{salePhaseId}")
    SalePhase update(@PathVariable long performanceId, @PathVariable long salePhaseId, @RequestBody CampaignService.Edit req) {
        if (req.startsAt() == null || req.endsAt() == null) {
            throw BusinessException.invalid("startsAt and endsAt are required");
        }
        return campaign.updatePhase(performanceId, salePhaseId, req);
    }

    @ForOrganizers
    @DeleteMapping("/api/admin/performances/{performanceId}/sale-phases/{salePhaseId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable long performanceId, @PathVariable long salePhaseId) {
        campaign.deletePhase(performanceId, salePhaseId);
    }
}
