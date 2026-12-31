package com.ticketing.ticketing.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.shared.BusinessException;
import com.ticketing.shared.QrSvg;

/** Vé của người mua. */
@RestController
class TicketController {

    private final TicketRepository repo;

    TicketController(TicketRepository repo) {
        this.repo = repo;
    }

    record Tickets(List<TicketRepository.Ticket> tickets) {
    }

    /** Rỗng khi đơn chưa có vé, hoặc không phải đơn của user này. */
    @GetMapping("/api/orders/{orderId}/tickets")
    ResponseEntity<Tickets> ofOrder(@PathVariable UUID orderId, @RequestHeader("X-User-Id") long userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Tickets(repo.ofOrder(orderId, userId)));
    }

    record MyTickets(List<TicketRepository.MyTicket> tickets) {
    }

    /** 200 vé mới nhất của mình, kể cả vé mua lại và vé được tặng. */
    @GetMapping("/api/tickets/mine")
    MyTickets mine(@RequestHeader("X-User-Id") long userId) {
        return new MyTickets(repo.ofUser(userId, 200));
    }

    @GetMapping("/api/tickets/{ticketId}")
    ResponseEntity<TicketRepository.Ticket> get(@PathVariable UUID ticketId, @RequestHeader("X-User-Id") long userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(find(ticketId, userId));
    }

    private TicketRepository.Ticket find(UUID ticketId, long userId) {
        return repo.find(ticketId, userId).orElseThrow(() -> BusinessException.notFound("ticket", ticketId));
    }

    @GetMapping(value = "/api/tickets/{ticketId}/qr.svg", produces = "image/svg+xml")
    ResponseEntity<String> qr(@PathVariable UUID ticketId, @RequestHeader("X-User-Id") long userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(QrSvg.of(find(ticketId, userId).qr()));
    }
}
