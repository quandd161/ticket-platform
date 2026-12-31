package com.ticketing.notification.internal;

import java.util.List;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.ticketing.identity.EmailCodeIssued;
import com.ticketing.identity.PasswordChanged;
import com.ticketing.identity.PasswordResetRequested;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;
import com.ticketing.shared.LocalTimes;

/** Thư về tài khoản. Chạy ngay trong transaction của {@code identity}: việc chính hỏng thì thư cũng không còn. */
@Component
class AccountMailer {

    private final Notifications notifications;

    AccountMailer(Notifications notifications) {
        this.notifications = notifications;
    }

    @EventListener
    void send(EmailCodeIssued e) {
        notifications.enqueue(List.of(new Message(e.userId(), Priority.HIGH, "email-code:" + e.userId() + ":" + e.issuedAt().toEpochMilli(),
                e.code() + " là mã xác minh email của bạn", "Mã dùng được trong 15 phút. Không phải bạn đăng ký thì bỏ qua thư này.", e.issuedAt(), e.expiresAt())));
    }

    @EventListener
    void send(PasswordResetRequested e) {
        String code = e.code().substring(0, 5) + "-" + e.code().substring(5);
        notifications.enqueue(List.of(new Message(e.userId(), Priority.HIGH, "password-reset:" + e.userId() + ":" + e.at().toEpochMilli(), "Đặt lại mật khẩu",
                "Mã đặt lại mật khẩu: %s. Mã dùng được tới %s. Không phải bạn yêu cầu thì bỏ qua thư này, mật khẩu vẫn như cũ.".formatted(code, LocalTimes.format(e.expiresAt())),
                e.at(), e.expiresAt())));
    }

    @EventListener
    void send(PasswordChanged e) {
        notifications.enqueue(List.of(new Message(e.userId(), Priority.HIGH, "password-changed:" + e.userId() + ":" + e.at().toEpochMilli(), "Mật khẩu đã được đổi",
                "Mật khẩu của bạn vừa được đổi lúc %s, và mọi thiết bị đã bị đăng xuất. Không phải bạn thì hãy đặt lại mật khẩu ngay.".formatted(LocalTimes.format(e.at())), e.at(), null)));
    }
}
