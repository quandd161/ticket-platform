package com.ticketing.identity;

import java.time.Instant;

/**
 * Phát trong transaction của lời mời, chỉ khi email đó đã có tài khoản; module notification báo cho họ.
 *
 * @param manager true = cùng quản lý sự kiện, false = soát vé
 */
public record StaffInvited(long userId, long inviteId, String organizer, boolean manager, Instant at, Instant expiresAt) {
}
