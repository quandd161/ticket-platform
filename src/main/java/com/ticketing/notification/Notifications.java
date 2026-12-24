package com.ticketing.notification;

import java.time.Instant;
import java.util.Collection;

/** API công khai của module notification. */
public interface Notifications {

    enum Priority {
        /** Người nhận đang chờ: vé, hoàn tiền. Luôn gửi trước. */
        HIGH,
        /** Gửi hàng loạt: nhắc giờ mở bán, báo suất diễn đổi. */
        BULK
    }

    /**
     * @param dedupKey  mỗi khoá chỉ tạo một thông báo, nên bên gọi chạy lại không gửi trùng
     * @param sendAt    chưa tới giờ thì chưa gửi
     * @param expiresAt quá mốc này mà chưa gửi được thì bỏ; null = luôn gửi
     */
    record Message(long userId, Priority priority, String dedupKey, String subject, String body, Instant sendAt, Instant expiresAt) {
    }

    /** Ghi vào hàng đợi trong transaction của bên gọi: việc chính rollback thì thông báo cũng không còn. Gửi đi sau đó. */
    void enqueue(Collection<Message> messages);

    /** Bỏ mọi lời nhắc mở bán chưa gửi của các đợt này. Trong transaction của bên gọi. */
    void dropSaleReminders(Collection<Long> salePhaseIds);
}
