package com.ticketing.campaign;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

/** API công khai của module campaign cho các module khác. */
public interface CampaignApi {

    /** Các đợt bán của một suất diễn, theo giờ mở. */
    List<SalePhase> phases(long performanceId);

    /**
     * Đợt đang bán tại {@code at} (giờ server) mà user này được mua. Đọc qua cache ngắn hạn vì nằm trên đường nóng.
     *
     * @throws com.ticketing.shared.BusinessException {@code 403 sale-not-open} nếu không có đợt nào đang mở,
     *         {@code 403 sale-access-required} nếu đợt chỉ dành cho người có mã hoặc trúng thăm
     */
    SalePhase openPhase(long performanceId, long userId, Instant at);

    /**
     * Cộng vào số vé đã chiếm của từng user. Gọi trong transaction của bên gọi, <b>trước</b> khi khoá dòng kho.
     *
     * @return false nếu có user vượt giới hạn; bên gọi phải rollback vì các dòng khác có thể đã được cộng
     */
    boolean tryAcquire(Collection<Quota> quotas);

    /** Trả lại số vé đã chiếm. Gọi trong transaction của bên gọi, <b>trước</b> khi khoá dòng kho. */
    void giveBack(Collection<Quota> quotas);
}
