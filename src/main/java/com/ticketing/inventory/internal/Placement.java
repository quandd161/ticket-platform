package com.ticketing.inventory.internal;

/**
 * Nơi sẽ trừ kho, chọn TRƯỚC khi mở transaction (đọc không khoá, có thể đã cũ).
 *
 * @param bucketNo bucket sẽ trừ; chỉ có nghĩa với {@link Kind#BUCKET}.
 */
record Placement(Kind kind, Integer bucketNo) {

    enum Kind {
        /** Chắc chắn không đủ vé: từ chối, không mở transaction. */
        SOLD_OUT,
        /** Trừ ở dòng {@code ga_inventory} (v0–v2b). */
        SINGLE_ROW,
        /** Trừ ở một bucket đã chọn (v2c). Trượt không có nghĩa là hết vé. */
        BUCKET,
        /** Còn vé nhưng phải khoá mọi bucket để lấy (v2c, vé lẻ). */
        ALL_BUCKETS
    }

    static final Placement SOLD_OUT = new Placement(Kind.SOLD_OUT, null);
    static final Placement SINGLE_ROW = new Placement(Kind.SINGLE_ROW, null);
    static final Placement ALL_BUCKETS = new Placement(Kind.ALL_BUCKETS, null);

    static Placement bucket(int bucketNo) {
        return new Placement(Kind.BUCKET, bucketNo);
    }
}
