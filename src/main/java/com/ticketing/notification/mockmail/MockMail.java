package com.ticketing.notification.mockmail;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.ticketing.shared.BusinessException;

/**
 * Nhà cung cấp email giả lập: chậm, lỗi, giới hạn tốc độ. Không gửi thư nào ra ngoài, chỉ cất vào bảng mock_mail. Đóng vai hệ thống ngoài nên
 * module notification chỉ nói chuyện với nó qua HTTP. Không dùng cho môi trường thật.
 */
@RestController
@ConditionalOnProperty("ticketing.notification.mock-mail-enabled")
class MockMail {

    /**
     * @param failureRate  tỉ lệ trả 503; một nửa số đó xảy ra SAU khi đã nhận thư, như khi mất response
     * @param maxPerSecond vượt thì trả 429; 0 = không giới hạn
     */
    record Config(int latencyMs, double failureRate, int maxPerSecond) {
    }

    record Incoming(String to, String subject, String body) {
    }

    private final JdbcClient jdbc;
    private volatile Config config = new Config(0, 0, 0);
    private long second;
    private int thisSecond;

    MockMail(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/mock-mail/config")
    Config config() {
        return config;
    }

    @PutMapping("/mock-mail/config")
    Config configure(@RequestBody Config c) {
        if (c.latencyMs() < 0 || c.failureRate() < 0 || c.failureRate() > 1 || c.maxPerSecond() < 0) {
            throw BusinessException.invalid("latencyMs and maxPerSecond must be >= 0 and failureRate between 0 and 1");
        }
        config = c;
        return c;
    }

    @GetMapping("/mock-mail/inbox")
    List<Incoming> inbox(@RequestParam String to) {
        return jdbc.sql("SELECT recipient, subject, body FROM mock_mail WHERE recipient = ? ORDER BY received_at, message_id LIMIT 100").param(to)
                .query((rs, i) -> new Incoming(rs.getString(1), rs.getString(2), rs.getString(3))).list();
    }

    @PostMapping("/mock-mail/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void receive(@RequestHeader("Idempotency-Key") UUID messageId, @RequestBody Incoming mail) throws InterruptedException {
        Config c = config;
        if (!withinRate(c.maxPerSecond())) {
            throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "mock-mail-throttled", "Too many messages this second");
        }
        Thread.sleep(Duration.ofMillis(c.latencyMs()));
        boolean fail = ThreadLocalRandom.current().nextDouble() < c.failureRate();
        if (!fail || ThreadLocalRandom.current().nextBoolean()) {
            jdbc.sql("INSERT INTO mock_mail (message_id, recipient, subject, body) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")
                    .params(messageId, mail.to(), mail.subject(), mail.body()).update();
        }
        if (fail) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "mock-mail-error", "Simulated provider failure");
        }
    }

    private synchronized boolean withinRate(int max) {
        long now = System.currentTimeMillis() / 1000;
        if (now != second) {
            second = now;
            thisSecond = 0;
        }
        return max == 0 || ++thisSecond <= max;
    }
}
