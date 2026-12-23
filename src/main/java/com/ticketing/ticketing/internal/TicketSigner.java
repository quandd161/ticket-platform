package com.ticketing.ticketing.internal;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * Nội dung mã QR: {@code base64url(payload ‖ chữ ký Ed25519 của payload)}, 146 ký tự. Payload 45 byte, big-endian: phiên bản (1) ‖ 4 byte đầu
 * SHA-256 của khoá công khai ‖ id vé (16) ‖ suất diễn (8) ‖ khu giá (8) ‖ ghế (8, 0 = vé đứng).
 * <p>
 * Dùng chữ ký bất đối xứng để máy quét offline kiểm tra được mà không giữ bí mật nào: mất một máy quét không làm lộ khả năng in vé.
 */
@Component
class TicketSigner {

    private static final byte VERSION = 1;
    private static final int KEY_ID_BYTES = 4;
    private static final int PAYLOAD_BYTES = 1 + KEY_ID_BYTES + 16 + 3 * 8;
    private static final int SIGNATURE_BYTES = 64;

    record Content(UUID ticketId, long performanceId, long priceZoneId, Long seatId) {
    }

    /** @param publicKey X.509 DER, base64 */
    record VerificationKey(String keyId, String publicKey) {
    }

    private final PrivateKey privateKey;
    private final byte[] keyId;
    private final Map<ByteBuffer, PublicKey> publicKeys = new HashMap<>();
    private final List<VerificationKey> published;

    TicketSigner(TicketingProperties props) {
        try {
            KeyFactory keys = KeyFactory.getInstance("Ed25519");
            privateKey = keys.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(props.privateKey())));
            keyId = keyId(props.publicKey());
            var all = new ArrayList<>(List.of(props.publicKey()));
            all.addAll(props.retiredPublicKeys());
            for (String key : all) {
                publicKeys.put(ByteBuffer.wrap(keyId(key)), keys.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(key))));
            }
            published = all.stream().map(k -> new VerificationKey(HexFormat.of().formatHex(keyId(k)), k)).toList();
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("ticketing.tickets.private-key and public-key must be a base64 DER Ed25519 key pair", e);
        }
        // Ghép nhầm cặp khoá thì mọi vé phát ra đều bị cổng từ chối: phát hiện ngay lúc khởi động.
        if (verify(sign(new Content(new UUID(0, 0), 0, 0, null))).isEmpty()) {
            throw new IllegalStateException("ticketing.tickets.public-key does not belong to private-key");
        }
    }

    private static byte[] keyId(String publicKey) {
        try {
            return Arrays.copyOf(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(publicKey)), KEY_ID_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    List<VerificationKey> verificationKeys() {
        return published;
    }

    String sign(Content c) {
        byte[] payload = ByteBuffer.allocate(PAYLOAD_BYTES).put(VERSION).put(keyId).putLong(c.ticketId().getMostSignificantBits())
                .putLong(c.ticketId().getLeastSignificantBits()).putLong(c.performanceId()).putLong(c.priceZoneId())
                .putLong(c.seatId() == null ? 0 : c.seatId()).array();
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(privateKey);
            signer.update(payload);
            byte[] all = Arrays.copyOf(payload, PAYLOAD_BYTES + SIGNATURE_BYTES);
            System.arraycopy(signer.sign(), 0, all, PAYLOAD_BYTES, SIGNATURE_BYTES);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(all);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Rỗng nếu không phải vé do ta phát. */
    Optional<Content> verify(String qr) {
        try {
            byte[] all = Base64.getUrlDecoder().decode(qr);
            if (all.length != PAYLOAD_BYTES + SIGNATURE_BYTES || all[0] != VERSION) {
                return Optional.empty();
            }
            PublicKey key = publicKeys.get(ByteBuffer.wrap(all, 1, KEY_ID_BYTES));
            if (key == null) {
                return Optional.empty();
            }
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(all, 0, PAYLOAD_BYTES);
            if (!verifier.verify(all, PAYLOAD_BYTES, SIGNATURE_BYTES)) {
                return Optional.empty();
            }
            ByteBuffer b = ByteBuffer.wrap(all, 1 + KEY_ID_BYTES, PAYLOAD_BYTES - 1 - KEY_ID_BYTES);
            UUID id = new UUID(b.getLong(), b.getLong());
            long performanceId = b.getLong();
            long priceZoneId = b.getLong();
            long seatId = b.getLong();
            return Optional.of(new Content(id, performanceId, priceZoneId, seatId == 0 ? null : seatId));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            return Optional.empty(); // không phải base64, hoặc chữ ký sai dạng
        }
    }
}
