package com.ticketing.transfer.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.ticketing.catalog.CatalogApi;
import com.ticketing.catalog.PerformanceInfo;
import com.ticketing.identity.UserDirectory;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.resale.ResaleApi;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;
import com.ticketing.shared.LocalTimes;
import com.ticketing.ticketing.TicketingApi;
import com.ticketing.ticketing.TicketingApi.OwnedTicket;
import com.ticketing.transfer.internal.TransferRepository.Status;
import com.ticketing.transfer.internal.TransferRepository.Transfer;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Tặng vé (ADR-0028). Vé chỉ đổi chủ khi người nhận đồng ý; trước đó người gửi vẫn vào cửa, bán lại hay trả vé được, và lời mời chết theo vé.
 * Thứ tự khoá: lời mời → vé → tin đăng.
 */
@Service
class TransferService {

    private final TransferRepository repo;
    private final TicketingApi tickets;
    private final ResaleApi resale;
    private final CatalogApi catalog;
    private final UserDirectory users;
    private final Notifications notifications;
    private final TransferProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;

    TransferService(TransferRepository repo, TicketingApi tickets, ResaleApi resale, CatalogApi catalog, UserDirectory users, Notifications notifications,
            TransferProperties props, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.repo = repo;
        this.tickets = tickets;
        this.resale = resale;
        this.catalog = catalog;
        this.users = users;
        this.notifications = notifications;
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
    }

    /** Mời lại đúng người đó thì nhận lại lời mời cũ. */
    Transfer offer(UUID ticketId, long userId, String email) {
        OwnedTicket ticket = tickets.owned(ticketId, userId).orElseThrow(() -> BusinessException.notFound("ticket", ticketId));
        if (!ticket.usable()) {
            throw notUsable();
        }
        PerformanceInfo show = requireOpen(ticket.performanceId());
        long to = users.findByEmail(email).orElseThrow(() -> new BusinessException(HttpStatus.UNPROCESSABLE_CONTENT, "recipient-not-found",
                "Nobody has a verified account with this email, ask them to register and verify it first"));
        if (to == userId) {
            throw BusinessException.invalid("this ticket is already yours");
        }
        if (ticket.giftFrom() != null && ticket.giftFrom() != to) {
            throw conflict("gifted-ticket", "A ticket you received can only go back to the person who paid for it");
        }
        var offer = new Transfer(Ids.uuidV7(), ticketId, ticket.performanceId(), userId, to, Status.PENDING, null);
        String sender = users.emails(List.of(userId)).emails().getOrDefault(userId, "Một người dùng");
        try {
            tx.executeWithoutResult(status -> {
                repo.insert(offer);
                notifications.enqueue(List.of(message(to, "transfer-offered:" + offer.id(), "Bạn được tặng vé " + show.eventName(),
                        "%s tặng bạn một vé %s, %s, tại %s. Vé chỉ thành của bạn khi bạn nhận, chậm nhất %s. Mã lời mời: %s."
                                .formatted(sender, show.eventName(), LocalTimes.format(show.startsAt()), show.venueName(), LocalTimes.format(closesAt(show)),
                                        offer.id()))));
            });
        } catch (DuplicateKeyException e) {
            return repo.pendingOf(ticketId).filter(t -> t.toUser() == to)
                    .orElseThrow(() -> conflict("already-offered", "This ticket is already offered to someone, withdraw that offer first"));
        }
        count("offered");
        return offer;
    }

    /** Idempotent: nhận lần nữa thì được đúng vé đó. */
    Transfer accept(UUID id, long userId) {
        Transfer seen = repo.find(id).filter(t -> t.toUser() == userId).orElseThrow(() -> notFound(id));
        if (seen.status() == Status.ACCEPTED) {
            return seen;
        }
        PerformanceInfo show = requireOpen(seen.performanceId());
        Transfer done = tx.execute(status -> {
            Transfer t = repo.lock(id).orElseThrow();
            if (t.status() == Status.ACCEPTED) {
                return t;
            }
            if (t.status() != Status.PENDING) {
                throw closed(t);
            }
            var newTicket = tickets.gift(t.ticketId(), t.fromUser(), t.toUser());
            if (newTicket.isEmpty()) { // người gửi đã vào cửa, bán hoặc trả vé
                repo.close(id, Status.WITHDRAWN, null);
                return null;
            }
            if (!resale.withdrawListingOf(t.ticketId())) {
                throw conflict("ticket-being-sold", "Someone is buying this ticket right now");
            }
            repo.close(id, Status.ACCEPTED, newTicket.get());
            notifications.enqueue(List.of(
                    message(t.toUser(), "transfer-received:" + id, "Vé của bạn đã sẵn sàng",
                            "Vé %s, %s, tại %s nay là của bạn. Mã vé: %s. Không chia sẻ mã QR: mỗi mã chỉ vào được một lần."
                                    .formatted(show.eventName(), LocalTimes.format(show.startsAt()), show.venueName(), newTicket.get())),
                    message(t.fromUser(), "transfer-accepted:" + id, "Vé đã được nhận: " + show.eventName(),
                            "Người bạn tặng đã nhận vé, mã QR cũ của bạn không còn dùng được.")));
            count("accepted");
            return repo.find(id).orElseThrow();
        });
        if (done == null) {
            throw notUsable();
        }
        return done;
    }

    /** Idempotent. */
    void decline(UUID id, long userId) {
        close(repo.find(id).filter(t -> t.toUser() == userId).orElseThrow(() -> notFound(id)), Status.DECLINED);
    }

    /** Idempotent. */
    void withdraw(UUID id, long userId) {
        close(repo.find(id).filter(t -> t.fromUser() == userId).orElseThrow(() -> notFound(id)), Status.WITHDRAWN);
    }

    private void close(Transfer t, Status to) {
        if (repo.close(t.id(), to, null)) {
            count(to.name().toLowerCase());
            return;
        }
        Transfer now = repo.find(t.id()).orElseThrow();
        if (now.status() == Status.ACCEPTED) {
            throw closed(now);
        }
    }

    // ----------

    private PerformanceInfo requireOpen(long performanceId) {
        PerformanceInfo show = catalog.performanceInfo(performanceId).orElseThrow();
        if (show.cancelled()) {
            throw conflict("performance-cancelled", "This performance was cancelled");
        }
        if (!clock.instant().isBefore(closesAt(show))) {
            throw conflict("transfer-closed", "Transfers for this performance closed at " + closesAt(show));
        }
        return show;
    }

    /** Tính từ giờ diễn hiện tại, nên suất diễn dời thì hạn dời theo. */
    private Instant closesAt(PerformanceInfo show) {
        return show.startsAt().minus(props.closesBefore());
    }

    private Message message(long userId, String key, String subject, String body) {
        return new Message(userId, Priority.HIGH, key, subject, body, clock.instant(), null);
    }

    private void count(String outcome) {
        meters.counter("ticketing.transfer", "outcome", outcome).increment();
    }

    private static BusinessException closed(Transfer t) {
        return conflict("transfer-" + t.status().name().toLowerCase(), "The offer is " + t.status());
    }

    private static BusinessException notUsable() {
        return conflict("ticket-not-usable", "This ticket was used, revoked or changed owner");
    }

    private static BusinessException notFound(UUID id) {
        return BusinessException.notFound("transfer", id);
    }

    private static BusinessException conflict(String type, String detail) {
        return new BusinessException(HttpStatus.CONFLICT, type, detail);
    }
}
