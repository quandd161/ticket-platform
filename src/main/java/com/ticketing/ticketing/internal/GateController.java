package com.ticketing.ticketing.internal;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.ForOrganizers;
import com.ticketing.identity.OrganizerLookup.Kind;
import com.ticketing.identity.OrganizerScope;
import com.ticketing.shared.BusinessException;

/** Cho máy quét (tài khoản GATE) và ban tổ chức (admin). */
@RestController
class GateController {

    static final int MAX_SCANS = 500;

    private final GateService gate;
    private final TicketRepository repo;

    GateController(GateService gate, TicketRepository repo) {
        this.gate = gate;
        this.repo = repo;
    }

    record CheckIns(Long performanceId, String device, List<GateService.Scan> scans) {
    }

    record Results(List<GateService.Outcome> results) {
    }

    @ForOrganizers
    @GetMapping("/api/gate/performances/{performanceId}/bundle")
    GateService.Bundle bundle(@PathVariable long performanceId, @RequestParam(required = false) String since) {
        return gate.bundle(performanceId, since);
    }

    @ForOrganizers
    @PostMapping("/api/gate/check-ins")
    Results checkIn(OrganizerScope scope, @RequestBody CheckIns r) {
        if (r.performanceId() == null || r.device() == null || r.device().isBlank() || r.device().length() > 100) {
            throw BusinessException.invalid("performanceId and device (1 to 100 characters) are required");
        }
        scope.require(Kind.PERFORMANCE, r.performanceId());
        if (r.scans() == null || r.scans().isEmpty() || r.scans().size() > MAX_SCANS) {
            throw BusinessException.invalid("scans must have 1 to " + MAX_SCANS + " items");
        }
        var ids = new HashSet<UUID>();
        for (var s : r.scans()) {
            if (s == null || s.scanId() == null || s.qr() == null || !ids.add(s.scanId())) {
                throw BusinessException.invalid("each scan needs a qr and its own scanId");
            }
        }
        return new Results(gate.checkIn(r.performanceId(), r.device(), r.scans()));
    }

    @ForOrganizers
    @GetMapping("/api/admin/performances/{performanceId}/gate-report")
    TicketRepository.GateReport report(@PathVariable long performanceId) {
        return repo.report(performanceId);
    }

    /** Thu hồi vé. Máy quét đang offline chỉ biết sau khi tải lại bundle. */
    @ForOrganizers
    @PostMapping("/api/admin/tickets/{ticketId}/revoke")
    void revoke(OrganizerScope scope, @PathVariable UUID ticketId) {
        if (scope.limited()) {
            scope.require(Kind.PERFORMANCE, repo.performanceOf(ticketId).orElseThrow(OrganizerScope::notYours));
        }
        if (!repo.revoke(ticketId)) {
            String status = repo.status(ticketId).orElseThrow(() -> BusinessException.notFound("ticket", ticketId));
            if (status.equals("REISSUED")) {
                throw new BusinessException(HttpStatus.CONFLICT, "ticket-reissued", "The ticket was resold, revoke the one that replaced it");
            }
            if (!status.equals("VOID")) {
                throw new BusinessException(HttpStatus.CONFLICT, "ticket-already-used", "The ticket was already used at the gate");
            }
        }
    }
}
