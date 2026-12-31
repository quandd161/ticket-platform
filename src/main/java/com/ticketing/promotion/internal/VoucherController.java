package com.ticketing.promotion.internal;

import java.time.Instant;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.ForOrganizers;
import com.ticketing.identity.OrganizerLookup.Kind;
import com.ticketing.identity.OrganizerScope;
import com.ticketing.promotion.internal.PromotionService.Voucher;
import com.ticketing.shared.BusinessException;

/** Admin. User dùng mã qua {@code voucherCode} lúc checkout. */
@RestController
class VoucherController {

    private final PromotionService promotion;

    VoucherController(PromotionService promotion) {
        this.promotion = promotion;
    }

    /** Đúng một trong {@code percentOff} và {@code amountOff}. {@code performanceId} trống = mọi suất diễn. */
    record CreateVoucher(String code, Long performanceId, Integer percentOff, Long amountOff, Long maxDiscount, Long minOrderAmount,
            Instant startsAt, Instant endsAt, int total) {
    }

    @ForOrganizers
    @PostMapping("/api/admin/vouchers")
    @ResponseStatus(HttpStatus.CREATED)
    Voucher create(OrganizerScope scope, @RequestBody CreateVoucher r) {
        if (scope.limited()) { // mã cho mọi suất diễn là giảm cả doanh thu của ban khác
            if (r.performanceId() == null) {
                throw BusinessException.invalid("performanceId is required, a code for every performance needs an admin");
            }
            scope.require(Kind.PERFORMANCE, r.performanceId());
        }
        if (r.code() == null || !r.code().strip().matches("[A-Za-z0-9-]{4,40}")) {
            throw BusinessException.invalid("code must have 4 to 40 letters, digits or dashes");
        }
        if ((r.percentOff() == null) == (r.amountOff() == null)
                || r.percentOff() != null && (r.percentOff() < 1 || r.percentOff() > 100) || r.amountOff() != null && r.amountOff() <= 0
                || r.maxDiscount() != null && r.maxDiscount() <= 0 || r.minOrderAmount() != null && r.minOrderAmount() < 0) {
            throw BusinessException.invalid("give either percentOff (1 to 100) or amountOff, and amounts must be > 0");
        }
        if (r.startsAt() == null || r.endsAt() == null || !r.endsAt().isAfter(r.startsAt()) || r.total() <= 0) {
            throw BusinessException.invalid("endsAt must be after startsAt and total must be > 0");
        }
        try {
            return promotion.create(new Voucher(0, r.code(), r.performanceId(), r.percentOff(), r.amountOff(), r.maxDiscount(),
                    r.minOrderAmount() == null ? 0 : r.minOrderAmount(), r.startsAt(), r.endsAt(), r.total(), r.total()));
        } catch (DuplicateKeyException e) {
            throw new BusinessException(HttpStatus.CONFLICT, "voucher-exists", "This code is already in use");
        }
    }

    @ForOrganizers
    @GetMapping("/api/admin/vouchers/{code}")
    Voucher get(OrganizerScope scope, @PathVariable String code) {
        Voucher found = promotion.find(code);
        if (scope.limited()) {
            if (found.performanceId() == null) {
                throw OrganizerScope.notYours();
            }
            scope.require(Kind.PERFORMANCE, found.performanceId());
        }
        return found;
    }
}
