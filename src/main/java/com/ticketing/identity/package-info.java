/**
 * Identity &amp; Anti-bot — tài khoản, JWT, rate limit. Sở hữu bảng user_account, email_verification, password_reset, two_factor, recovery_code, organizer, staff_invite và các key {@code rl:*} ở Redis. Module khác nhận
 * user đã xác thực qua header {@code X-User-Id}, do {@link com.ticketing.identity.internal.IdentityFilter} gắn vào từ token.
 */
package com.ticketing.identity;
