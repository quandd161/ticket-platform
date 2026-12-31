package com.ticketing.ticketing;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** API công khai của module ticketing. */
public interface TicketingApi {

    /**
     * @param usable   còn vào cửa được: chưa dùng, chưa thu hồi, chưa đổi chủ
     * @param paidAs   vé lúc được trả tiền. Khác {@code id} khi vé đã qua chuyển nhượng; tìm số tiền đã trả thì tìm theo id này
     * @param giftFrom người đã trả tiền, khi đó không phải là chủ vé; null = chủ vé tự trả
     */
    record OwnedTicket(UUID id, UUID orderId, long orderItemId, long performanceId, long priceZoneId, Long seatId, boolean usable, UUID paidAs, Long giftFrom) {
    }

    /** Rỗng nếu vé không phải của user này. */
    Optional<OwnedTicket> owned(UUID ticketId, long userId);

    /**
     * Đổi chủ, trong transaction của bên gọi: mã cũ chết, {@code to} có vé mới với mã mới cho đúng chỗ đó.
     *
     * @return id vé mới; rỗng nếu {@code from} không còn vé dùng được (đã vào cửa, bị thu hồi, đã đổi chủ)
     */
    Optional<UUID> reissue(UUID ticketId, long from, long to);

    /** Như {@link #reissue}, nhưng {@code to} không trả tiền: vé mới nhớ ai đã trả (ADR-0028). */
    Optional<UUID> gift(UUID ticketId, long from, long to);

    // ---------- huỷ suất diễn, trả vé (ADR-0026). Trong transaction của bên gọi; vé đã vào cửa thì giữ nguyên ----------

    /** Chủ vé trả lại vé: mã chết. @return false nếu người này không còn vé dùng được */
    boolean giveUp(UUID ticketId, long userId);

    void revokeOrders(Collection<UUID> orderIds);

    /** Quét cả bảng vé. @return số vé vừa thu hồi */
    int revokeAll(long performanceId);

    /** Những người đang có vé dùng được. Quét cả bảng vé. */
    List<Long> holders(long performanceId);

    /** Những người có vé được tặng vừa bị thu hồi: họ không có đơn nào để nhận thông báo hoàn tiền. Quét cả bảng vé. */
    List<Long> revokedGiftHolders(long performanceId);

    /** Có ai đã vào cửa bằng mã đã chết của vé này không (máy quét offline chưa kịp biết). */
    boolean enteredWithDeadCode(UUID ticketId);
}
