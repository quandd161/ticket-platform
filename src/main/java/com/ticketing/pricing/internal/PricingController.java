package com.ticketing.pricing.internal;

import java.time.Instant;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PriceChange;
import com.ticketing.identity.ForOrganizers;
import com.ticketing.shared.BusinessException;

@RestController
class PricingController {

    private final PricingService pricing;
    private final PricingRepository repo;
    private final CatalogApi catalog;

    PricingController(PricingService pricing, PricingRepository repo, CatalogApi catalog) {
        this.pricing = pricing;
        this.repo = repo;
        this.catalog = catalog;
    }

    record SetPrice(Long price) {
    }

    /** @param effectiveAt null = giá vốn đã như vậy */
    record PriceSet(long priceZoneId, long price, Instant effectiveAt) {
    }

    /** @param changes mới nhất trước, kèm lý do của từng lần đổi */
    record Overview(long performanceId, List<PricingRule> rules, List<PriceChange> changes) {
    }

    @ForOrganizers
    @PutMapping("/api/admin/price-zones/{priceZoneId}/pricing-rule")
    PricingRule save(@PathVariable long priceZoneId, @RequestBody PricingService.RuleSpec spec) {
        return pricing.save(priceZoneId, spec);
    }

    /** Giá đứng yên ở mức hiện tại. */
    @ForOrganizers
    @DeleteMapping("/api/admin/price-zones/{priceZoneId}/pricing-rule")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable long priceZoneId) {
        pricing.remove(priceZoneId);
    }

    @ForOrganizers
    @PutMapping("/api/admin/price-zones/{priceZoneId}/price")
    PriceSet setPrice(@PathVariable long priceZoneId, @RequestBody SetPrice req) {
        if (req.price() == null) {
            throw BusinessException.invalid("price is required");
        }
        return new PriceSet(priceZoneId, req.price(), pricing.setPrice(priceZoneId, req.price()).orElse(null));
    }

    @ForOrganizers
    @GetMapping("/api/admin/performances/{performanceId}/pricing")
    Overview overview(@PathVariable long performanceId) {
        return new Overview(performanceId, repo.ofPerformance(performanceId), catalog.priceChanges(performanceId));
    }
}
