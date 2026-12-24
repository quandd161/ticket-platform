package com.ticketing.payment.internal;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.payment.internal.StatementRepository.Issue;
import com.ticketing.payment.internal.StatementRepository.Run;
import com.ticketing.shared.BusinessException;

/** Cho người trực: đối chiếu với sao kê của cổng thanh toán, xem các khoản lệch, cho hoàn (ADR-0025). */
@RestController
class StatementController {

    private static final Duration MAX_RANGE = Duration.ofDays(31);
    private static final int MAX_REFUNDS = 500;

    private final StatementCheck check;
    private final StatementRepository repo;

    StatementController(StatementCheck check, StatementRepository repo) {
        this.check = check;
        this.repo = repo;
    }

    record Range(Instant from, Instant to) {
    }

    record Runs(List<Run> runs) {
    }

    record Issues(List<Issue> issues, UUID nextCursor) {
    }

    record RefundRequest(List<UUID> references) {
    }

    @PostMapping("/api/admin/statement-checks")
    Run run(@RequestBody Range range) {
        if (range.from() == null || range.to() == null || !range.from().isBefore(range.to()) || Duration.between(range.from(), range.to()).compareTo(MAX_RANGE) > 0) {
            throw BusinessException.invalid("from must be before to, at most " + MAX_RANGE.toDays() + " days apart");
        }
        return check.check(range.from(), range.to());
    }

    @GetMapping("/api/admin/statement-checks")
    Runs runs(@RequestParam(defaultValue = "20") int limit) {
        return new Runs(repo.latestRuns(limit(limit, 100)));
    }

    @GetMapping("/api/admin/payment-issues")
    Issues issues(@RequestParam(defaultValue = "true") boolean open, @RequestParam(required = false) UUID after, @RequestParam(defaultValue = "100") int limit) {
        Issue last = after == null ? null : repo.issue(after).orElseThrow(() -> BusinessException.notFound("issue", after));
        int size = limit(limit, 500);
        List<Issue> page = repo.issues(open, last, size);
        return new Issues(page, page.size() == size ? page.getLast().reference() : null);
    }

    @PostMapping("/api/admin/payment-issues/refund")
    StatementCheck.Refunds refund(@RequestBody RefundRequest request, @RequestHeader("X-User-Id") long admin) {
        if (request.references() == null || request.references().isEmpty() || request.references().size() > MAX_REFUNDS) {
            throw BusinessException.invalid("references must contain 1 to " + MAX_REFUNDS + " ids");
        }
        return check.refund(request.references(), admin);
    }

    private static int limit(int asked, int max) {
        if (asked < 1 || asked > max) {
            throw BusinessException.invalid("limit must be 1 to " + max);
        }
        return asked;
    }
}
