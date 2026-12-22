package com.ticketing.campaign.internal;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SaleAccessController {

    record AccessCode(String accessCode) {
    }

    record Registration(long salePhaseId, SaleAccessService.RegistrationStatus status) {
    }

    private final SaleAccessService access;

    SaleAccessController(SaleAccessService access) {
        this.access = access;
    }

    @PostMapping("/api/sale-phases/{salePhaseId}/access")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlock(@PathVariable long salePhaseId, @RequestHeader("X-User-Id") long userId, @RequestBody AccessCode req) {
        access.unlock(salePhaseId, userId, req.accessCode());
    }

    @PostMapping("/api/sale-phases/{salePhaseId}/registration")
    Registration register(@PathVariable long salePhaseId, @RequestHeader("X-User-Id") long userId,
            @RequestHeader("X-Device-Id") String deviceId) {
        return new Registration(salePhaseId, access.register(salePhaseId, userId, deviceId));
    }

    @GetMapping("/api/sale-phases/{salePhaseId}/registration")
    Registration registration(@PathVariable long salePhaseId, @RequestHeader("X-User-Id") long userId) {
        return new Registration(salePhaseId, access.status(salePhaseId, userId));
    }

    /** Công khai, để ai cũng kiểm tra lại được kết quả bốc thăm. */
    @GetMapping("/api/sale-phases/{salePhaseId}/lottery")
    SaleAccessService.Lottery lottery(@PathVariable long salePhaseId) {
        return access.lottery(salePhaseId);
    }
}
