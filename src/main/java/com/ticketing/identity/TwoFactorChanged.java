package com.ticketing.identity;

import java.time.Instant;

/**
 * Phát trong transaction của việc đó; module notification báo cho chủ tài khoản.
 *
 * @param codesLeft số mã dự phòng còn lại, chỉ có nghĩa với {@code RECOVERY_CODE_USED}
 */
public record TwoFactorChanged(long userId, What what, int codesLeft, Instant at) {

    public enum What {
        TURNED_ON, TURNED_OFF, REMOVED_BY_ADMIN, RECOVERY_CODE_USED,
        /** Sai mã quá nhiều lần. Người này đã gõ đúng mật khẩu. */
        BLOCKED
    }
}
