package com.ticketing.campaign;

import java.util.List;

/** Đóng bán vĩnh viễn. Tách khỏi {@link CampaignApi} cùng lý do với {@link SalePhaseLookup}. */
public interface SaleClosing {

    /**
     * Suất diễn không còn đợt bán nào nữa, kể cả đợt tạo sau. Trong transaction của bên gọi. Người đang chờ mua ở các instance và service khác thấy sau
     * tối đa 5 giây (cache của {@link OpenPhases}).
     *
     * @return id các đợt vừa bị đóng
     */
    List<Long> closeSale(long performanceId);
}
