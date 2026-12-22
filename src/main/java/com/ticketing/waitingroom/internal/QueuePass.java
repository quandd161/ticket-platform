package com.ticketing.waitingroom.internal;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

/**
 * Pass vào mua: {@code <hạn epoch ms>.<chữ ký>}, chữ ký gồm cả suất diễn và user nên không đưa cho người khác dùng được. Kiểm tra chỉ
 * tốn CPU, không hỏi Redis: request không có pass bị chặn rất rẻ, và Redis chết thì người đã vào vẫn mua tiếp được.
 */
@Component
class QueuePass {

    static final String HEADER = "X-Queue-Pass";

    private final SecretKeySpec key;

    QueuePass(WaitingRoomProperties props) {
        this.key = new SecretKeySpec(props.passSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    String issue(long performanceId, long userId, long expiresAtMs) {
        return expiresAtMs + "." + sign(performanceId, userId, expiresAtMs);
    }

    boolean isValid(String pass, long performanceId, long userId, Instant now) {
        int dot = pass == null ? -1 : pass.indexOf('.');
        if (dot < 0) {
            return false;
        }
        long expiresAtMs;
        try {
            expiresAtMs = Long.parseLong(pass.substring(0, dot));
        } catch (NumberFormatException e) {
            return false;
        }
        return expiresAtMs > now.toEpochMilli() && MessageDigest.isEqual(
                sign(performanceId, userId, expiresAtMs).getBytes(StandardCharsets.UTF_8),
                pass.substring(dot + 1).getBytes(StandardCharsets.UTF_8));
    }

    private String sign(long performanceId, long userId, long expiresAtMs) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            byte[] signature = mac.doFinal((performanceId + ":" + userId + ":" + expiresAtMs).getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
