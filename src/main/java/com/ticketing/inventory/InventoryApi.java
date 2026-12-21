package com.ticketing.inventory;

import java.util.List;

/** API công khai của module inventory cho các module khác. */
public interface InventoryApi {

    /** Khởi tạo kho vé đứng cho một khu GA của suất diễn. Trả về id ga_inventory. */
    long initializeGa(long performanceId, long sectionId, long priceZoneId, int total);

    /** Khởi tạo kho ghế: mỗi ghế một dòng AVAILABLE. */
    void initializeSeats(long performanceId, long priceZoneId, long[] seatIds);

    List<GaAvailability> gaAvailability(long performanceId);
}
