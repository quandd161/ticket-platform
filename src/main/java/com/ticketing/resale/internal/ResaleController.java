package com.ticketing.resale.internal;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.identity.ForOrganizers;
import com.ticketing.resale.internal.ResaleRepository.Listing;
import com.ticketing.resale.internal.ResaleRepository.Report;
import com.ticketing.resale.internal.ResaleRepository.ResaleOrder;
import com.ticketing.resale.internal.ResaleService.Reserved;
import com.ticketing.shared.BusinessException;

@RestController
class ResaleController {

    private static final int MARKET_SIZE = 100;

    private final ResaleService resale;
    private final PayoutService payouts;
    private final ResaleRepository repo;
    private final Clock clock;

    ResaleController(ResaleService resale, PayoutService payouts, ResaleRepository repo, Clock clock) {
        this.resale = resale;
        this.payouts = payouts;
        this.repo = repo;
        this.clock = clock;
    }

    /** Không có người bán và id vé: ai cũng xem được. */
    record Offer(UUID listingId, long priceZoneId, Long seatId, long price, String currency, Instant closesAt) {
    }

    record Offers(List<Offer> listings) {
    }

    record MyListing(UUID listingId, UUID ticketId, long performanceId, long price, String currency, String status, Instant closesAt) {
        static MyListing of(Listing l) {
            return new MyListing(l.id(), l.ticketId(), l.performanceId(), l.price(), l.currency(), l.status(), l.closesAt());
        }
    }

    record MyListings(List<MyListing> listings) {
    }

    record ListRequest(Long price) {
    }

    record CheapestRequest(Long priceZoneId, Long maxPrice) {
    }

    /** @param ticketId vé của người mua, khi {@code PAID}: {@code GET /api/tickets/{id}} */
    record OrderResponse(UUID orderId, UUID listingId, String status, long price, String currency, Instant expiresAt, Instant serverTime, UUID ticketId) {
        static OrderResponse of(ResaleOrder o) {
            return new OrderResponse(o.id(), o.listingId(), o.status().name(), o.price(), o.currency(), o.expiresAt(), Instant.now(), o.newTicketId());
        }
    }

    // ---------- người bán ----------

    @PostMapping("/api/tickets/{ticketId}/resale")
    MyListing list(@PathVariable UUID ticketId, @RequestHeader("X-User-Id") long userId, @RequestBody ListRequest req) {
        if (req.price() == null) {
            throw BusinessException.invalid("price is required");
        }
        return MyListing.of(resale.list(ticketId, userId, req.price()));
    }

    @GetMapping("/api/resale/listings/mine")
    MyListings mine(@RequestHeader("X-User-Id") long userId) {
        return new MyListings(repo.ofSeller(userId).stream().map(MyListing::of).toList());
    }

    @DeleteMapping("/api/resale/listings/{listingId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void withdraw(@PathVariable UUID listingId, @RequestHeader("X-User-Id") long userId) {
        resale.withdraw(listingId, userId);
    }

    // ---------- người mua ----------

    /** Của một khu giá, rẻ nhất trước. */
    @GetMapping("/api/performances/{performanceId}/resale")
    Offers market(@PathVariable long performanceId, @RequestParam long priceZoneId) {
        return new Offers(repo.market(performanceId, priceZoneId, clock.instant(), MARKET_SIZE).stream()
                .map(l -> new Offer(l.id(), l.priceZoneId(), l.seatId(), l.price(), l.currency(), l.closesAt())).toList());
    }

    @PostMapping("/api/resale/listings/{listingId}/orders")
    ResponseEntity<OrderResponse> reserve(@PathVariable UUID listingId, @RequestHeader("X-User-Id") long userId,
            @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return respond(resale.reserve(listingId, userId, idempotencyKey));
    }

    @PostMapping("/api/performances/{performanceId}/resale/orders")
    ResponseEntity<OrderResponse> reserveCheapest(@PathVariable long performanceId, @RequestHeader("X-User-Id") long userId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @RequestBody CheapestRequest req) {
        if (req.priceZoneId() == null || req.maxPrice() == null) {
            throw BusinessException.invalid("priceZoneId and maxPrice are required");
        }
        return respond(resale.reserveCheapest(performanceId, req.priceZoneId(), req.maxPrice(), userId, idempotencyKey));
    }

    private static ResponseEntity<OrderResponse> respond(Reserved r) {
        return ResponseEntity.status(r.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(OrderResponse.of(r.order()));
    }

    @GetMapping("/api/resale/orders/{orderId}")
    OrderResponse get(@PathVariable UUID orderId, @RequestHeader("X-User-Id") long userId) {
        return OrderResponse.of(resale.get(orderId, userId));
    }

    @PostMapping("/api/resale/orders/{orderId}/cancel")
    OrderResponse cancel(@PathVariable UUID orderId, @RequestHeader("X-User-Id") long userId) {
        return OrderResponse.of(resale.cancel(orderId, userId));
    }

    // ---------- ban tổ chức ----------

    @ForOrganizers
    @GetMapping("/api/admin/performances/{performanceId}/resale-report")
    Report report(@PathVariable long performanceId) {
        return repo.report(performanceId);
    }

    @PostMapping("/api/admin/resale/payouts/{orderId}/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void approve(@PathVariable UUID orderId) {
        payouts.approve(orderId);
    }
}
