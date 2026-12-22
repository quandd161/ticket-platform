package com.ticketing.catalog;

import java.util.Collection;
import java.util.Map;

/** API công khai của module catalog cho các module khác. */
public interface CatalogApi {

    /** Giá theo id khu giá. Id không tồn tại thì không có trong kết quả. */
    Map<Long, Price> prices(Collection<Long> priceZoneIds);
}
