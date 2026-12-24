package com.ticketing.identity.internal;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Cụm khác hỏi email của tài khoản đăng ký ở cụm này, để gửi thư về vé họ mua ở đó. Bản sao chỉ đọc cũng trả lời được. */
@RestController
class PeerAccounts {

    static final String PATH = "/internal/region/account-emails";

    private final AccountDirectory accounts;

    PeerAccounts(AccountDirectory accounts) {
        this.accounts = accounts;
    }

    @PostMapping(PATH)
    Map<Long, String> emails(@RequestBody List<Long> userIds) {
        return accounts.registeredHere(userIds);
    }
}
