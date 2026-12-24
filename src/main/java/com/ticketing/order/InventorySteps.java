package com.ticketing.order;

import java.util.UUID;

/**
 * Các bước của đơn diễn ra ở inventory (ADR-0016). Monolith gọi thẳng và biết kết quả ngay; khi tách service thì gửi lệnh qua
 * outbox + Kafka và kết quả về sau, qua {@link OrderApi#saleDecided}.
 */
public interface InventorySteps {

    enum Answer {
        SOLD,
        /** Vé không còn được giữ. */
        GONE,
        /** Lệnh đã ghi vào outbox, sẽ có kết quả sau. */
        LATER
    }

    /** Bán vé của hold. Gọi trong transaction đổi trạng thái đơn. Gửi lại được. */
    Answer confirmSale(UUID orderId, UUID holdId);

    /** Trả vé, phần làm trong transaction huỷ đơn: ghi outbox để không bao giờ quên. Monolith không làm gì ở đây. */
    void releaseWithOrder(UUID holdId);

    /** Trả vé, phần làm sau khi đơn đã huỷ xong: monolith gọi thẳng inventory. Có thể được gọi nhiều lần. */
    void releaseAfterOrder(UUID holdId);

    /**
     * Trả một vé đã bán về kho (ADR-0026). Gọi trong transaction ghi nhận việc đó, và gọi lại cho tới khi transaction ấy commit: inventory bỏ qua lần trùng.
     *
     * @param seatId null = vé đứng
     */
    void returnTicket(UUID ticketId, UUID holdId, Long seatId);

    /** Vé đã bán mà đơn chưa ghi nhận. Chỉ xảy ra khi bán vé và ghi đơn làm liền nhau (monolith + v3). */
    boolean soldWithoutOrder(UUID holdId);
}
