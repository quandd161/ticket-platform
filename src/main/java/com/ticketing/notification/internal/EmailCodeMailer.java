package com.ticketing.notification.internal;

import java.util.List;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.ticketing.identity.EmailCodeIssued;
import com.ticketing.notification.Notifications;
import com.ticketing.notification.Notifications.Message;
import com.ticketing.notification.Notifications.Priority;

/** Chạy ngay trong transaction của {@code identity}: tạo mã hỏng thì thư cũng không còn. */
@Component
class EmailCodeMailer {

    private final Notifications notifications;

    EmailCodeMailer(Notifications notifications) {
        this.notifications = notifications;
    }

    @EventListener
    void send(EmailCodeIssued e) {
        notifications.enqueue(List.of(new Message(e.userId(), Priority.HIGH, "email-code:" + e.userId() + ":" + e.issuedAt().toEpochMilli(),
                e.code() + " là mã xác minh email của bạn", "Mã dùng được trong 15 phút. Không phải bạn đăng ký thì bỏ qua thư này.", e.issuedAt(), e.expiresAt())));
    }
}
