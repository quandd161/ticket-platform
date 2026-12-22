package com.ticketing.catalog;

/** Giá một vé, theo đơn vị nhỏ nhất của {@code currency}. */
public record Price(long amount, String currency) {
}
