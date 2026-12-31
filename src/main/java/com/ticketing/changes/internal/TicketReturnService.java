package com.ticketing.changes.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.changes.internal.ChangeRepository.Return;
import com.ticketing.order.InventorySteps;
import com.ticketing.order.OrderApi;
import com.ticketing.payment.PaymentApi;
import com.ticketing.resale.ResaleApi;
import com.ticketing.shared.BusinessException;
import com.ticketing.ticketing.TicketingApi;
import com.ticketing.ticketing.TicketingApi.OwnedTicket;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Khách trả lại một vé (ADR-0026): vé chết và lệnh hoàn tiền nằm chung một transaction. Vé về kho ở transaction riêng ngay sau đó, để dòng kho nóng chỉ bị khoá
 * trong chốc lát; chết ở giữa thì job làm nốt. Thứ tự khoá: tiền → đơn → vé → tin đăng.
 */
@Service
class TicketReturnService {

    private static final Logger log = LoggerFactory.getLogger(TicketReturnService.class);

    private final ChangeRepository repo;
    private final CatalogApi catalog;
    private final OrderApi orders;
    private final InventorySteps inventory;
    private final PaymentApi payments;
    private final TicketingApi tickets;
    private final ResaleApi resale;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    TicketReturnService(ChangeRepository repo, CatalogApi catalog, OrderApi orders, InventorySteps inventory, PaymentApi payments, TicketingApi tickets,
            ResaleApi resale, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.catalog = catalog;
        this.orders = orders;
        this.inventory = inventory;
        this.payments = payments;
        this.tickets = tickets;
        this.resale = resale;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    /** Idempotent: trả lần nữa thì nhận lại kết quả lần đầu. */
    Return giveBack(UUID ticketId, long userId) {
        var before = repo.returnOf(ticketId, userId);
        if (before.isPresent()) {
            return before.get();
        }
        OwnedTicket ticket = tickets.owned(ticketId, userId).orElseThrow(() -> BusinessException.notFound("ticket", ticketId));
        if (ticket.giftFrom() != null) {
            throw ShowChangeService.conflict("gifted-ticket", "Only the person who paid for this ticket can return it, give it back to them first");
        }
        if (catalog.performanceInfo(ticket.performanceId()).orElseThrow().cancelled()) {
            throw ShowChangeService.cancelled();
        }
        var window = repo.window(ticket.performanceId()).filter(w -> clock.instant().isBefore(w.closesAt()))
                .orElseThrow(() -> ShowChangeService.conflict("returns-closed", "Tickets of this performance cannot be returned now"));
        try {
            Return done = tx.execute(status -> giveBack(ticket, userId, window.feePercent()));
            meters.counter("ticketing.changes", "outcome", "ticket-returned").increment();
            restockNow(ticketId);
            return done;
        } catch (DataIntegrityViolationException | BusinessException e) {
            // Bấm hai lần: bản thua chờ bản thắng ở dòng tiền hoặc dòng vé, rồi thấy vé không còn dùng được
            return repo.returnOf(ticketId, userId).orElseThrow(() -> e);
        }
    }

    private Return giveBack(OwnedTicket ticket, long userId, int feePercent) {
        // Vé mua lại: người này trả tiền ở đơn mua lại, với giá ở đó. Người bán vẫn được trả tiền như thường.
        var purchase = resale.purchaseOf(ticket.paidAs());
        var firstSale = orders.paidPerTicket(ticket.orderItemId());
        long paid = purchase.map(ResaleApi.Purchase::price).orElse(firstSale.amount());
        long fee = Math.multiplyExact(paid, (long) feePercent) / 100;
        long amount = paid - fee;
        if (amount > 0) {
            payments.refundPart(ticket.id(), purchase.map(ResaleApi.Purchase::orderId).orElse(ticket.orderId()), userId, amount, "ticket-returned");
        }
        var place = orders.ticketReturned(ticket.orderId(), ticket.orderItemId(), purchase.isPresent() ? 0 : amount);
        if (place.isEmpty() || !tickets.giveUp(ticket.id(), userId)) {
            throw ShowChangeService.conflict("ticket-not-usable", "This ticket was used, revoked, sold or already returned");
        }
        if (!resale.withdrawListingOf(ticket.id())) {
            throw ShowChangeService.conflict("ticket-being-sold", "Someone is buying this ticket right now");
        }
        var done = new Return(ticket.id(), userId, ticket.performanceId(), place.get().holdId(), place.get().seatId(), place.get().gaInventoryId(), amount, fee,
                firstSale.currency());
        repo.insert(done);
        return done;
    }

    Optional<Return> find(UUID ticketId, long userId) {
        return repo.returnOf(ticketId, userId);
    }

    boolean moneySent(Return r) {
        return r.amount() == 0 || payments.refundSent(r.ticketId());
    }

    /** Vé của lần trả bị đứt giữa chừng. @return số vé vừa về kho */
    int restockLeftovers(Instant before, int limit) {
        int n = 0;
        for (UUID id : repo.notRestocked(before, limit)) {
            n += restockNow(id) ? 1 : 0;
        }
        return n;
    }

    private boolean restockNow(UUID ticketId) {
        try {
            tx.executeWithoutResult(status -> repo.takeForRestock(ticketId, clock.instant())
                    .ifPresent(r -> inventory.returnTicket(ticketId, r.holdId(), r.seatId()))); // dòng kho là câu cuối trước COMMIT
            return true;
        } catch (RuntimeException e) {
            log.warn("Ticket {} will go back on sale later: {}", ticketId, e.toString());
            return false;
        }
    }
}
