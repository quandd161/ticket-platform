package com.ticketing.transfer.internal;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.UserDirectory;
import com.ticketing.shared.BusinessException;
import com.ticketing.transfer.internal.TransferRepository.Transfer;

@RestController
class TransferController {

    private static final int SHOWN = 100;

    private final TransferService transfers;
    private final TransferRepository repo;
    private final UserDirectory users;

    TransferController(TransferService transfers, TransferRepository repo, UserDirectory users) {
        this.transfers = transfers;
        this.repo = repo;
        this.users = users;
    }

    record OfferRequest(String email) {
    }

    /**
     * @param ticketId vé của người đang xem: vé đem tặng với người gửi; vé mới với người nhận, null khi chưa nhận
     * @param other    email của người bên kia; null khi lúc này không hỏi được
     */
    record View(UUID id, long performanceId, boolean incoming, String other, String status, UUID ticketId) {
    }

    record Views(List<View> transfers) {
    }

    @PostMapping("/api/tickets/{ticketId}/transfer")
    @ResponseStatus(HttpStatus.CREATED)
    View offer(@PathVariable UUID ticketId, @RequestHeader("X-User-Id") long userId, @RequestBody OfferRequest req) {
        if (req.email() == null || req.email().isBlank()) {
            throw BusinessException.invalid("email is required");
        }
        return view(List.of(transfers.offer(ticketId, userId, req.email())), userId).getFirst();
    }

    @GetMapping("/api/transfers")
    Views mine(@RequestHeader("X-User-Id") long userId) {
        return new Views(view(repo.of(userId, SHOWN), userId));
    }

    @PostMapping("/api/transfers/{id}/accept")
    View accept(@PathVariable UUID id, @RequestHeader("X-User-Id") long userId) {
        return view(List.of(transfers.accept(id, userId)), userId).getFirst();
    }

    @PostMapping("/api/transfers/{id}/decline")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decline(@PathVariable UUID id, @RequestHeader("X-User-Id") long userId) {
        transfers.decline(id, userId);
    }

    /** Người gửi rút lại, khi bên kia chưa nhận. */
    @DeleteMapping("/api/transfers/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void withdraw(@PathVariable UUID id, @RequestHeader("X-User-Id") long userId) {
        transfers.withdraw(id, userId);
    }

    private List<View> view(List<Transfer> list, long me) {
        var emails = users.emails(list.stream().flatMap(t -> Stream.of(t.fromUser(), t.toUser())).filter(u -> u != me).distinct().toList()).emails();
        return list.stream().map(t -> {
            boolean incoming = t.toUser() == me;
            return new View(t.id(), t.performanceId(), incoming, emails.get(incoming ? t.fromUser() : t.toUser()), t.status().name(),
                    incoming ? t.newTicketId() : t.ticketId());
        }).toList();
    }
}
