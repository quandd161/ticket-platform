package com.ticketing.catalog;

/**
 * @param price    như {@link CatalogApi#latestPrice}
 * @param capacity tổng số vé của khu giá
 */
public record PriceZoneInfo(long id, long performanceId, long price, int capacity) {
}
