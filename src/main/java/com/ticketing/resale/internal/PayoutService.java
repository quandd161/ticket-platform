package com.ticketing.resale.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.payment.PaymentApi;
import com.ticketing.resale.internal.ResaleRepository.Listing;
import com.ticketing.resale.internal.ResaleRepository.Payout;
import com.ticketing.region.Standby;
import com.ticketing.shared.BusinessException;
import com.ticketing.ticketing.TicketingApi;

import io.micrometer.core.instrument.MeterRegistry;

/** Trả tiền cho người bán sau buổi diễn (ADR-0022). Lúc đó máy quét offline đã đồng bộ, nên biết được ai bán vé rồi vẫn vào bằng mã cũ. */
@Service
class PayoutService {

    private static final Logger log = LoggerFactory.getLogger(PayoutService.class);

    private final ResaleRepository repo;
    private final TicketingApi tickets;
    private final CatalogApi catalog;
    private final PaymentApi payments;
    private final Notifications notifications;
    private final ResaleProperties props;
    private final TransactionTemplate tx;
    private final Standby standby;
    private final Clock clock;
    private final MeterRegistry meters;

    PayoutService(ResaleRepository repo, TicketingApi tickets, CatalogApi catalog, PaymentApi payments, Notifications notifications,
            ResaleProperties props, TransactionTemplate tx, Standby standby, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.tickets = tickets;
        this.catalog = catalog;
        this.payments = payments;
        this.notifications = notifications;
        this.props = props;
        this.tx = tx;
        this.standby = standby;
        this.clock = clock;
        this.meters = meters;
    }

    /** Nhiều instance cùng chạy vẫn an toàn: cổng bỏ qua yêu cầu trùng theo id đơn. @return số khoản đã trả */
    int payDue() {
        Instant now = clock.instant();
        int paid = 0;
        Payout after = null;
        List<Payout> page;
        do {
            page = repo.duePayouts(now, after, props.jobBatchSize());
            if (!page.isEmpty()) {
                standby.awaitCopied(); // như lúc hoàn tiền: vùng chủ cũ đang bị cô lập không được chuyển tiền ra
            }
            for (Payout p : page) {
                try {
                    paid += settle(p) ? 1 : 0;
                } catch (RuntimeException e) {
                    log.warn("Payout {} will be retried: {}", p.orderId(), e.toString());
                }
                after = p;
            }
        } while (page.size() == props.jobBatchSize());
        return paid;
    }

    private boolean settle(Payout p) {
        Listing sold = soldBy(p);
        // due_at được sửa theo ngay sau khi suất diễn dời, nhưng tiền đi rồi là không lấy lại được: hỏi lại giờ diễn
        var show = catalog.performanceInfo(sold.performanceId()).orElseThrow();
        if (show.cancelled() || clock.instant().isBefore(show.startsAt().plus(props.payoutDelay()))) {
            return false;
        }
        if (p.status().equals("PENDING") && tickets.enteredWithDeadCode(sold.ticketId())) {
            if (repo.movePayout(p.orderId(), "PENDING", "WITHHELD")) {
                log.warn("Payout {} withheld: seller {} sold a ticket whose old code was used at the gate", p.orderId(), p.sellerId());
                meters.counter("ticketing.resale", "outcome", "payout-withheld").increment();
            }
            return false;
        }
        payments.payOut(p.orderId(), p.sellerId(), p.amount(), p.currency());
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!repo.movePayout(p.orderId(), p.status(), "PAID")) {
                return false; // instance khác vừa làm xong
            }
            notifications.enqueue(List.of(new Message(p.sellerId(), Priority.HIGH, "resale-payout:" + p.orderId(), "Đã chuyển tiền bán vé",
                    "Khoản %,d %s từ vé bạn bán lại đã được chuyển.".formatted(p.amount(), p.currency()), clock.instant(), null)));
            return true;
        }));
    }

    private Listing soldBy(Payout p) {
        return repo.order(p.orderId()).flatMap(o -> repo.listing(o.listingId())).orElseThrow();
    }

    /** Ban tổ chức xem xong và cho trả. Idempotent. */
    void approve(UUID orderId) {
        Payout p = repo.payout(orderId).orElseThrow(() -> BusinessException.notFound("payout", orderId));
        if (p.status().equals("PENDING")) {
            throw new BusinessException(HttpStatus.CONFLICT, "payout-not-withheld", "This payout is not withheld, it is due at " + p.dueAt());
        }
        repo.movePayout(orderId, "WITHHELD", "APPROVED");
    }
}
