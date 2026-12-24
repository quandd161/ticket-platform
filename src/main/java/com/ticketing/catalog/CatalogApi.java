package com.ticketing.catalog;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** API công khai của module catalog cho các module khác. */
public interface CatalogApi {

    /**
     * Giá phải trả cho vé được giữ lúc {@code heldAt}, theo id khu giá (ADR-0023). Hỏi lúc nào cũng ra cùng kết quả. Id không tồn tại thì không có
     * trong kết quả.
     */
    Map<Long, Price> prices(Collection<Long> priceZoneIds, Instant heldAt);

    /** Hỏi cả inventory, nên không gọi trong transaction. */
    Optional<PriceZoneInfo> priceZone(long priceZoneId);

    /** Giá mới nhất đã quyết định, kể cả khi còn vài giây nữa mới có hiệu lực. */
    long latestPrice(long priceZoneId);

    /**
     * Đổi giá, trong transaction của bên gọi. Transaction phải xong trong khoảng một giây, nếu không sẽ bị huỷ. Người đang giữ vé không bị ảnh hưởng.
     *
     * @return giờ có hiệu lực, sau vài giây; rỗng nếu giá không đổi
     */
    Optional<Instant> changePrice(long priceZoneId, long price, String reason);

    /** 1.000 lần đổi giá gần nhất, mới nhất trước. */
    List<PriceChange> priceChanges(long performanceId);

    Optional<PerformanceInfo> performanceInfo(long performanceId);

    // ---------- chỉ dành cho module changes, vì còn nhiều việc khác phải làm theo (ADR-0026) ----------

    /** @param startsAt giờ diễn mà bên gọi đã xem. @return false nếu suất diễn đã huỷ, hoặc giờ diễn không còn là {@code startsAt} */
    boolean cancelPerformance(long performanceId, Instant startsAt);

    /** @return false như {@link #cancelPerformance} */
    boolean movePerformance(long performanceId, Instant from, Instant to);
}
