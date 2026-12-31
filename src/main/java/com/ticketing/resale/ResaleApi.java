package com.ticketing.resale;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** API công khai của module resale, cho việc huỷ, dời suất diễn và trả vé (ADR-0026). */
public interface ResaleApi {

    /** Một lần mua lại vé: {@code orderId} là đơn đã trả {@code price}. */
    record Purchase(UUID orderId, long price, String currency) {
    }

    /** Rỗng nếu vé này được mua lần đầu, không qua chợ. @param paidAs xem {@link com.ticketing.ticketing.TicketingApi.OwnedTicket} */
    Optional<Purchase> purchaseOf(UUID paidAs);

    /** Rút tin đăng của vé nếu có, trong transaction của bên gọi. @return false nếu đang có người mua vé này */
    boolean withdrawListingOf(UUID ticketId);

    /** Suất diễn đã dời: giờ đóng chợ và giờ trả tiền người bán tính lại theo giờ mới. Gọi lại được. */
    void showMoved(long performanceId, Instant startsAt);

    /**
     * Suất diễn đã huỷ: đóng chợ, hoàn tiền cho mọi người mua lại, và không trả tiền người bán nữa (họ được hoàn tiền vé gốc). Mở transaction riêng cho
     * từng phần; gọi lại cho tới khi xong.
     *
     * @return true nếu không còn gì để làm
     */
    boolean showCancelled(long performanceId, String reason);

    /** Bao lâu sau giờ diễn thì tiền tới người bán; từ đó không huỷ suất diễn được nữa. */
    Duration payoutDelay();
}
