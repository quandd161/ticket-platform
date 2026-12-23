package com.ticketing.ticketing;

import java.util.Optional;
import java.util.UUID;

/** API công khai của module ticketing. */
public interface TicketingApi {

    /** @param usable còn vào cửa được: chưa dùng, chưa thu hồi, chưa đổi chủ */
    record OwnedTicket(UUID id, long orderItemId, long performanceId, long priceZoneId, Long seatId, boolean usable) {
    }

    /** Rỗng nếu vé không phải của user này. */
    Optional<OwnedTicket> owned(UUID ticketId, long userId);

    /**
     * Đổi chủ, trong transaction của bên gọi: mã cũ chết, {@code to} có vé mới với mã mới cho đúng chỗ đó.
     *
     * @return id vé mới; rỗng nếu {@code from} không còn vé dùng được (đã vào cửa, bị thu hồi, đã đổi chủ)
     */
    Optional<UUID> reissue(UUID ticketId, long from, long to);

    /** Có ai đã vào cửa bằng mã đã chết của vé này không (máy quét offline chưa kịp biết). */
    boolean enteredWithDeadCode(UUID ticketId);
}
