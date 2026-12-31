package com.ticketing.identity.internal;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.ticketing.shared.BusinessException;

/** JWT HS256. Kiểm tra không cần DB hay Redis; token bị thu hồi trước hạn thì xem {@link EndedSessionCache}. */
@Component
class Tokens {

    record Issued(String accessToken, Instant expiresAt) {
    }

    /**
     * @param verified   đã chứng minh là chủ của email, lúc nhận token
     * @param generation thế hệ phiên của tài khoản lúc nhận token
     * @param organizerId ban tổ chức mà người này làm việc cho, chỉ với {@code ORGANIZER} và {@code GATE}. null = không thuộc ban nào
     * @param twoFactor  phiên này mở bằng mật khẩu cộng một mã thứ hai (ADR-0032)
     */
    record Identity(long userId, String role, boolean verified, int generation, Long organizerId, boolean twoFactor) {

        Identity(long userId, String role, boolean verified, int generation) {
            this(userId, role, verified, generation, null, false);
        }
    }

    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final IdentityProperties props;
    private final Clock clock;

    Tokens(IdentityProperties props, Clock clock) {
        byte[] secret = props.jwtSecret().getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            throw new IllegalStateException("ticketing.identity.jwt-secret needs at least 32 bytes");
        }
        SecretKey key = new SecretKeySpec(secret, "HmacSHA256");
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        this.decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        this.props = props;
        this.clock = clock;
    }

    Issued issue(Identity who) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(props.tokenTtl());
        var claims = JwtClaimsSet.builder().subject(Long.toString(who.userId())).claim("role", who.role()).claim("verified", who.verified())
                .claim("gen", who.generation()).issuedAt(now)
                .expiresAt(expiresAt);
        if (who.organizerId() != null) {
            claims.claim("org", who.organizerId());
        }
        if (who.twoFactor()) {
            claims.claim("2fa", true);
        }
        return new Issued(encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build()))
                .getTokenValue(), expiresAt);
    }

    Identity verify(String token) {
        try {
            Jwt jwt = decoder.decode(token);
            return new Identity(Long.parseLong(jwt.getSubject()), jwt.getClaimAsString("role"), Boolean.TRUE.equals(jwt.getClaimAsBoolean("verified")),
                    jwt.getClaim("gen") instanceof Number gen ? gen.intValue() : 0,
                    jwt.getClaim("org") instanceof Number org ? org.longValue() : null, Boolean.TRUE.equals(jwt.getClaimAsBoolean("2fa")));
        } catch (JwtException | NumberFormatException e) {
            throw BusinessException.unauthenticated("Invalid or expired token");
        }
    }
}
