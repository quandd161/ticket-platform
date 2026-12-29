package com.ticketing.inventory.internal;

import java.util.OptionalInt;

/**
 * Cách trừ kho vé đứng. Mỗi phiên bản P2 (v0 → v3) là một implementation, chọn bằng
 * {@code ticketing.inventory.ga-strategy}. Được gọi bên trong transaction tạo hold.
 */
interface GaReservationStrategy {

    InventoryProperties.GaStrategy kind();

    /** @return true nếu trừ được {@code quantity} vé; false nếu không đủ. */
    boolean reserve(long gaInventoryId, int quantity);

    /**
     * true: ghi hold/hold_item TRƯỚC rồi mới trừ kho, để lock trên dòng kho chỉ giữ từ lúc trừ tới COMMIT.
     * Đổi lại, request hết vé đã INSERT xong mới biết và phải rollback.
     */
    default boolean lockLate() {
        return false;
    }

    /**
     * true: dòng kho luôn được ghi bằng câu cuối gửi kèm COMMIT ({@link #reserveAndCommit}, {@link InventoryRepository#THEN_COMMIT}), nên khoá
     * dòng nóng không bao giờ chờ app.
     */
    default boolean commitsWithStock() {
        return false;
    }

    /**
     * Trừ kho và COMMIT trong một lượt gửi. Chỉ gọi khi transaction do chính bên gọi mở và không còn gì phải ghi: mọi câu SQL sau lời gọi này
     * nằm ở một transaction khác.
     *
     * @return true: đã COMMIT xong. false: không đủ vé, transaction đã hỏng và phải rollback.
     */
    default boolean reserveAndCommit(long gaInventoryId, int quantity) {
        throw new UnsupportedOperationException(kind() + " does not commit by itself");
    }

    /**
     * Kiểm tra nhanh trước khi mở transaction. true = chắc chắn hết vé, từ chối luôn.
     * Được phép đọc số cũ (không lock): quyết định cuối cùng vẫn là {@link #reserve}.
     */
    default boolean definitelySoldOut(long gaInventoryId, int quantity) {
        return false;
    }

    /** Chọn nơi trừ kho, trước khi mở transaction. Chỉ v2c cần ghi đè. */
    default Placement plan(long gaInventoryId, int quantity) {
        return definitelySoldOut(gaInventoryId, quantity) ? Placement.SOLD_OUT : Placement.SINGLE_ROW;
    }

    /** Trừ một bucket. @return false nếu bucket đó không đủ (kho có thể vẫn còn vé ở bucket khác). */
    default boolean reserveBucket(long gaInventoryId, int bucketNo, int quantity) {
        throw new UnsupportedOperationException(kind() + " has no buckets");
    }

    /**
     * Khoá mọi bucket, gom vé nếu cần rồi trừ. Gọi khi transaction chưa giữ lock bucket nào.
     *
     * @return bucket đã trừ; rỗng nếu tổng vé thật sự không đủ.
     */
    default OptionalInt reserveAcrossBuckets(long gaInventoryId, int quantity) {
        throw new UnsupportedOperationException(kind() + " has no buckets");
    }
}
