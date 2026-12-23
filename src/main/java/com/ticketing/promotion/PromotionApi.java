package com.ticketing.promotion;

import java.util.Collection;
import java.util.UUID;

/** API công khai của module promotion, dành cho module order. */
public interface PromotionApi {

    /** Số tiền được giảm, chưa trừ lượt nào của voucher. */
    record Discount(long voucherId, long amount) {
    }

    /**
     * Kiểm tra sớm, trước khi biết giá trị đơn. Chỉ đọc, nên mã đã hết bị từ chối mà không đụng tới dòng đang bị tranh nhau.
     *
     * @throws com.ticketing.shared.BusinessException {@code 422 voucher-invalid}, {@code 409 voucher-exhausted}
     */
    void check(String code);

    /** Như {@link #check}, cộng điều kiện về suất diễn và giá trị đơn. */
    Discount quote(String code, long performanceId, long subtotal);

    /**
     * Trừ một lượt cho đơn. Gọi trong transaction tạo đơn, và phải là việc cuối cùng: mọi đơn dùng chung mã đều chờ nhau ở đây.
     *
     * @throws com.ticketing.shared.BusinessException {@code 409 voucher-already-used}, {@code 409 voucher-exhausted}
     */
    void redeem(Discount discount, UUID orderId, long userId);

    /** Đơn không thành: trả lại lượt dùng. Gọi trong transaction đóng đơn. Đơn không có voucher hoặc đã trả rồi thì bỏ qua. */
    void release(Collection<UUID> orderIds);
}
