package com.ticketing.inventory;

import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

/**
 * Module khác cài đặt để hoãn việc thu hồi hold quá hạn (đơn đang chờ tiền về, ADR-0003 §6). Đặt interface ở đây để
 * inventory không phụ thuộc ngược vào module dùng nó.
 */
public interface HoldExpiryGuard {

    /** Các hold quá hạn tại {@code now} nhưng chưa được thu hồi. */
    Collection<UUID> holdsToKeep(Instant now);
}
