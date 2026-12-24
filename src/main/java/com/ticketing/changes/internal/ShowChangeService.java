package com.ticketing.changes.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.campaign.SaleClosing;
import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.changes.internal.ChangeRepository.Change;
import com.ticketing.changes.internal.ChangeRepository.Kind;
import com.ticketing.changes.internal.ChangeRepository.Window;
import com.ticketing.notification.Notifications;
import com.ticketing.resale.ResaleApi;
import com.ticketing.shared.BusinessException;

/**
 * Quyết định của ban tổ chức (ADR-0026). Mỗi quyết định là một transaction nhỏ, không phụ thuộc số vé đã bán; phần theo từng đơn do {@link ChangeWorker} làm sau.
 */
@Service
class ShowChangeService {

    private static final Logger log = LoggerFactory.getLogger(ShowChangeService.class);

    private final ChangeRepository repo;
    private final CatalogApi catalog;
    private final SaleClosing sales;
    private final Notifications notifications;
    private final ChangesProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;

    ShowChangeService(ChangeRepository repo, CatalogApi catalog, SaleClosing sales, Notifications notifications, ResaleApi resale, ChangesProperties props,
            TransactionTemplate tx, Clock clock) {
        if (props.cancelUntil().compareTo(resale.payoutDelay()) >= 0) {
            throw new IllegalStateException("ticketing.changes.cancel-until must be shorter than ticketing.resale.payout-delay: sellers would already have been paid");
        }
        this.repo = repo;
        this.catalog = catalog;
        this.sales = sales;
        this.notifications = notifications;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
    }

    /** Ngừng bán và hoàn tiền tất cả. Idempotent: huỷ lần nữa thì nhận lại lần đầu. */
    Change cancel(long performanceId, String reason, long admin) {
        requireReason(reason);
        var before = repo.cancellation(performanceId);
        if (before.isPresent()) {
            return before.get();
        }
        PerformanceInfo show = show(performanceId);
        Instant now = clock.instant();
        if (now.isAfter(show.startsAt().plus(props.cancelUntil()))) {
            throw conflict("performance-over", "This performance started at " + show.startsAt() + " and can no longer be cancelled");
        }
        return change(() -> {
            if (!catalog.cancelPerformance(performanceId, show.startsAt())) {
                return repo.cancellation(performanceId).orElse(null); // hai người cùng bấm, hoặc vừa có người dời
            }
            notifications.dropSaleReminders(sales.closeSale(performanceId));
            log.warn("Admin {} cancelled performance {}: {}", admin, performanceId, reason);
            return repo.insert(Kind.CANCELLED, performanceId, reason, show.startsAt(), null, admin, now);
        });
    }

    /**
     * Đổi giờ diễn. Vé đã bán vẫn dùng được, và ai không đi được thì trả lại, không mất phí.
     *
     * @param refundUntil null = theo cấu hình. Dài hơn mức cho phép thì bị cắt lại
     */
    Change reschedule(long performanceId, Instant startsAt, Instant refundUntil, String reason, long admin) {
        requireReason(reason);
        Instant now = clock.instant();
        if (startsAt == null || startsAt.isBefore(now.plus(props.minNotice()))) {
            throw BusinessException.invalid("startsAt must be at least " + props.minNotice().toHours() + " hours from now");
        }
        if (refundUntil != null && !refundUntil.isAfter(now)) {
            throw BusinessException.invalid("refundUntil must be in the future");
        }
        PerformanceInfo show = show(performanceId);
        if (show.cancelled()) {
            throw cancelled();
        }
        if (!now.isBefore(show.startsAt())) {
            throw conflict("performance-started", "This performance started at " + show.startsAt() + "; it can only be cancelled");
        }
        if (show.startsAt().equals(startsAt)) {
            throw conflict("same-time", "This performance already starts at " + startsAt);
        }
        Instant asked = refundUntil == null ? now.plus(props.refundWindow()) : refundUntil;
        Instant latest = startsAt.minus(props.returnsCloseBefore());
        return change(() -> {
            if (!catalog.movePerformance(performanceId, show.startsAt(), startsAt)) {
                return null;
            }
            repo.save(new Window(performanceId, asked.isBefore(latest) ? asked : latest, 0));
            log.warn("Admin {} moved performance {} from {} to {}: {}", admin, performanceId, show.startsAt(), startsAt, reason);
            return repo.insert(Kind.RESCHEDULED, performanceId, reason, show.startsAt(), startsAt, admin, now);
        });
    }

    private Change change(Supplier<Change> work) {
        Change done = tx.execute(status -> work.get());
        if (done == null) {
            throw conflict("performance-changed", "Someone else just changed this performance, look at it again");
        }
        return done;
    }

    /** Cho trả vé tới {@code closesAt}, giữ lại {@code feePercent} phần trăm. Đặt giờ ở quá khứ là đóng lại. */
    Window openWindow(long performanceId, Instant closesAt, int feePercent) {
        if (closesAt == null || feePercent < 0 || feePercent > 100) {
            throw BusinessException.invalid("closesAt and feePercent from 0 to 100 are required");
        }
        PerformanceInfo show = show(performanceId);
        if (show.cancelled()) {
            throw cancelled();
        }
        Instant latest = show.startsAt().minus(props.returnsCloseBefore());
        if (closesAt.isAfter(latest)) {
            throw BusinessException.invalid("closesAt must not be after " + latest);
        }
        var window = new Window(performanceId, closesAt, feePercent);
        repo.save(window);
        return window;
    }

    private PerformanceInfo show(long performanceId) {
        return catalog.performanceInfo(performanceId).orElseThrow(() -> BusinessException.notFound("performance", performanceId));
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw BusinessException.invalid("reason must have 1 to 500 characters, ticket holders will read it");
        }
    }

    static BusinessException cancelled() {
        return conflict("performance-cancelled", "This performance was cancelled, every ticket is refunded automatically");
    }

    static BusinessException conflict(String type, String detail) {
        return new BusinessException(HttpStatus.CONFLICT, type, detail);
    }
}
