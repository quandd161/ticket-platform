package com.ticketing.identity.internal;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Cụm khác hỏi về tài khoản đăng ký ở cụm này: email để gửi thư về vé họ mua ở đó, và phiên nào đã bị thu hồi. Bản sao chỉ đọc cũng trả lời được. */
@RestController
class PeerAccounts {

    static final String PATH = "/internal/region/account-emails";
    static final String ENDED = "/internal/region/ended-sessions";
    static final String BY_EMAIL = "/internal/region/account-by-email";

    private final AccountDirectory accounts;
    private final AccountSessions sessions;

    PeerAccounts(AccountDirectory accounts, AccountSessions sessions) {
        this.accounts = accounts;
        this.sessions = sessions;
    }

    @PostMapping(PATH)
    Map<Long, String> emails(@RequestBody List<Long> userIds) {
        return accounts.registeredHere(userIds);
    }

    /** Token của tài khoản ở cụm này dùng được ở mọi cụm, nên thu hồi cũng phải tới mọi cụm. */
    @GetMapping(ENDED)
    Map<Long, Integer> ended(@RequestParam Instant since) {
        return sessions.endedSince(since);
    }

    record EmailQuery(String email) {
    }

    /** @param userId null = không có ở cụm này */
    record Found(Long userId) {
    }

    /** POST chứ không GET, để email không nằm trong URL và log. */
    @PostMapping(BY_EMAIL)
    Found byEmail(@RequestBody EmailQuery query) {
        return new Found(accounts.registeredHere(query.email()).orElse(null));
    }
}
