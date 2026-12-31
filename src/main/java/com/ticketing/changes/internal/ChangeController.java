package com.ticketing.changes.internal;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.changes.internal.ChangeRepository.Change;
import com.ticketing.changes.internal.ChangeRepository.Return;
import com.ticketing.changes.internal.ChangeRepository.Window;
import com.ticketing.identity.ForOrganizers;
import com.ticketing.shared.BusinessException;

@RestController
class ChangeController {

    private final ShowChangeService changes;
    private final TicketReturnService returns;
    private final ChangeRepository repo;

    ChangeController(ShowChangeService changes, TicketReturnService returns, ChangeRepository repo) {
        this.changes = changes;
        this.returns = returns;
        this.repo = repo;
    }

    record CancelRequest(String reason) {
    }

    record RescheduleRequest(Instant startsAt, Instant refundUntil, String reason) {
    }

    record WindowRequest(Instant closesAt, Integer feePercent) {
    }

    record Changes(List<Change> changes) {
    }

    /** @param status {@code PENDING}: đang chờ gửi sang cổng thanh toán; {@code SENT}: cổng đã nhận lệnh hoàn */
    record ReturnView(UUID ticketId, long amount, long fee, String currency, String status) {
    }

    // ---------- ban tổ chức ----------

    /** 202: đã ngừng bán; hoàn tiền chạy tiếp ở phía sau, xem {@code doneAt} ở {@link #changes}. */
    @ForOrganizers
    @PostMapping("/api/admin/performances/{performanceId}/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Change cancel(@PathVariable long performanceId, @RequestHeader("X-User-Id") long admin, @RequestBody CancelRequest req) {
        return changes.cancel(performanceId, req.reason(), admin);
    }

    @ForOrganizers
    @PostMapping("/api/admin/performances/{performanceId}/reschedule")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Change reschedule(@PathVariable long performanceId, @RequestHeader("X-User-Id") long admin, @RequestBody RescheduleRequest req) {
        return changes.reschedule(performanceId, req.startsAt(), req.refundUntil(), req.reason(), admin);
    }

    @ForOrganizers
    @GetMapping("/api/admin/performances/{performanceId}/changes")
    Changes changes(@PathVariable long performanceId) {
        return new Changes(repo.ofPerformance(performanceId));
    }

    @ForOrganizers
    @PutMapping("/api/admin/performances/{performanceId}/refund-window")
    Window openWindow(@PathVariable long performanceId, @RequestBody WindowRequest req) {
        return changes.openWindow(performanceId, req.closesAt(), req.feePercent() == null ? 0 : req.feePercent());
    }

    // ---------- người giữ vé ----------

    @GetMapping("/api/performances/{performanceId}/refund-window")
    Window window(@PathVariable long performanceId) {
        return repo.window(performanceId).orElseThrow(() -> BusinessException.notFound("refund window of performance", performanceId));
    }

    @PostMapping("/api/tickets/{ticketId}/refund")
    ReturnView giveBack(@PathVariable UUID ticketId, @RequestHeader("X-User-Id") long userId) {
        return view(returns.giveBack(ticketId, userId));
    }

    @GetMapping("/api/tickets/{ticketId}/refund")
    ReturnView refund(@PathVariable UUID ticketId, @RequestHeader("X-User-Id") long userId) {
        return view(returns.find(ticketId, userId).orElseThrow(() -> BusinessException.notFound("refund of ticket", ticketId)));
    }

    private ReturnView view(Return r) {
        return new ReturnView(r.ticketId(), r.amount(), r.fee(), r.currency(), returns.moneySent(r) ? "SENT" : "PENDING");
    }
}
