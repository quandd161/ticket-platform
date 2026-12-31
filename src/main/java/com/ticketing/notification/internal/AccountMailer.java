package com.ticketing.notification.internal;

import java.util.List;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.ticketing.identity.EmailCodeIssued;
import com.ticketing.identity.PasswordChanged;
import com.ticketing.identity.PasswordResetRequested;
import com.ticketing.identity.StaffInvited;
import com.ticketing.identity.TwoFactorChanged;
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

    @EventListener
    void send(StaffInvited e) {
        notifications.enqueue(List.of(new Message(e.userId(), Priority.HIGH, "staff-invite:" + e.inviteId() + ":" + e.at().toEpochMilli(),
                "%s mời bạn %s".formatted(e.organizer(), e.manager() ? "cùng quản lý sự kiện" : "soát vé"),
                "Đăng nhập rồi mở trang Tài khoản để nhận hoặc từ chối, trước %s. Nhận thì các thiết bị khác của bạn sẽ phải đăng nhập lại. Không quen họ thì cứ từ chối.".formatted(LocalTimes.format(e.expiresAt())),
                e.at(), e.expiresAt())));
    }

    @EventListener
    void send(TwoFactorChanged e) {
        String at = LocalTimes.format(e.at());
        String[] mail = switch (e.what()) {
            case TURNED_ON -> new String[] { "Đã bật đăng nhập hai lớp", "Tài khoản của bạn vừa bật đăng nhập hai lớp, hoặc chuyển nó sang điện thoại khác, lúc %s. Không phải bạn thì nhờ một quản trị viên khoá tài khoản ngay.".formatted(at) };
            case TURNED_OFF -> new String[] { "Đã tắt đăng nhập hai lớp", "Đăng nhập hai lớp của bạn vừa được tắt lúc %s. Không phải bạn thì đổi mật khẩu và bật lại ngay.".formatted(at) };
            case REMOVED_BY_ADMIN -> new String[] { "Quản trị viên đã gỡ đăng nhập hai lớp", "Quản trị viên vừa gỡ đăng nhập hai lớp khỏi tài khoản của bạn lúc %s, để bạn cài lại. Bạn không nhờ việc này thì đổi mật khẩu ngay.".formatted(at) };
            case RECOVERY_CODE_USED -> new String[] { "Một mã dự phòng vừa được dùng", "Có người đăng nhập bằng mã dự phòng của bạn lúc %s. Còn %d mã. Không phải bạn thì đổi mật khẩu và cài lại đăng nhập hai lớp ngay.".formatted(at, e.codesLeft()) };
            case BLOCKED -> new String[] { "Có người nhập sai mã đăng nhập nhiều lần", "Lúc %s có người nhập đúng mật khẩu của bạn nhưng sai mã đăng nhập 5 lần. Đăng nhập bị chặn 15 phút. Không phải bạn thì đổi mật khẩu ngay: họ đang biết mật khẩu cũ.".formatted(at) };
        };
        notifications.enqueue(List.of(new Message(e.userId(), Priority.HIGH, "two-factor:" + e.what() + ":" + e.userId() + ":" + e.at().toEpochMilli(), mail[0], mail[1], e.at(), null)));
    }
}
