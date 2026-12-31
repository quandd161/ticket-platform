package com.ticketing.ticketing.internal;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.ticketing.shared.BusinessException;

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
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(svg(find(ticketId, userId).qr()));
    }

    private static String svg(String content) {
        BitMatrix m;
        try {
            m = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0,
                    Map.of(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M, EncodeHintType.MARGIN, 4));
        } catch (WriterException e) {
            throw new IllegalStateException(e);
        }
        var path = new StringBuilder();
        for (int y = 0; y < m.getHeight(); y++) {
            for (int x = 0; x < m.getWidth(); x++) {
                if (m.get(x, y)) {
                    path.append('M').append(x).append(' ').append(y).append("h1v1h-1z");
                }
            }
        }
        return """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %d %d" shape-rendering="crispEdges">\
                <rect width="100%%" height="100%%" fill="#fff"/><path d="%s"/></svg>""".formatted(m.getWidth(), m.getHeight(), path);
    }
}
