package com.ticketing.inventory;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** API công khai của module inventory cho các module khác. */
public interface InventoryApi {

    /** Khởi tạo kho vé đứng cho một khu GA của suất diễn. Trả về id ga_inventory. */
    long initializeGa(long performanceId, long sectionId, long priceZoneId, int total);

    /** Khởi tạo kho ghế: mỗi ghế một dòng AVAILABLE. */
    void initializeSeats(long performanceId, long sectionId, long priceZoneId, List<SeatPosition> seats);

    /** Khu có ghế của suất diễn → khu giá. */
    Map<Long, Long> seatedSections(long performanceId);

    List<GaAvailability> gaAvailability(long performanceId);

    /**
     * Gắn hold với một đơn. Từ lúc này user không huỷ thẳng hold được nữa. Gọi lại trả về {@code orderId} của lần đầu,
     * bỏ qua {@code proposedOrderId}, nên lần checkout bị hỏng giữa chừng làm lại được.
     *
     * @throws com.ticketing.shared.BusinessException {@code 404}, hoặc {@code 410 hold-expired}
     */
    HeldTickets beginCheckout(UUID holdId, long userId, UUID proposedOrderId);

    /**
     * Bán vé của hold: ACTIVE → CONVERTED, quota giữ nguyên. Gọi lại vẫn trả true. Ném lỗi {@code 503} khi chưa kết luận được.
     *
     * @return false nếu vé đã được trả về kho
     */
    boolean confirmSale(UUID holdId);

    boolean isSold(UUID holdId);

    /** Trả vé của hold đã checkout về kho. Hold không còn ACTIVE: không làm gì. */
    void releaseHold(UUID holdId);
}
