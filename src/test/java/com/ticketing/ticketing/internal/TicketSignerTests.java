package com.ticketing.ticketing.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class TicketSignerTests {

    private final KeyPair first = keys();
    private final TicketSigner.Content ticket = new TicketSigner.Content(UUID.randomUUID(), 12, 34, 56L);

    private static KeyPair keys() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String base64(java.security.Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    private static TicketSigner signer(java.security.Key privateKey, java.security.Key publicKey, String... retired) {
        return new TicketSigner(new TicketingProperties(base64(privateKey), base64(publicKey), List.of(retired), true, Duration.ZERO, 1));
    }

    @Test
    void readsBackWhatItSigned() {
        var signer = signer(first.getPrivate(), first.getPublic());
        assertThat(signer.sign(ticket)).hasSize(146);
        assertThat(signer.verify(signer.sign(ticket))).contains(ticket);
        var standing = new TicketSigner.Content(ticket.ticketId(), 12, 34, null);
        assertThat(signer.verify(signer.sign(standing))).contains(standing);
    }

    @Test
    void changingAnyByteBreaksTheSignature() {
        var signer = signer(first.getPrivate(), first.getPublic());
        byte[] good = Base64.getUrlDecoder().decode(signer.sign(ticket));
        for (int i = 0; i < good.length; i++) {
            byte[] bad = good.clone();
            bad[i] ^= 1;
            assertThat(signer.verify(Base64.getUrlEncoder().withoutPadding().encodeToString(bad))).as("byte %d", i).isEmpty();
        }
        for (String junk : List.of("", "x", "không phải base64", "https://example.com", "A".repeat(146), "A".repeat(10_000))) {
            assertThat(signer.verify(junk)).as(junk).isEmpty();
        }
    }

    @Test
    void ticketsOfARetiredKeyStayValidUntilTheKeyIsRemoved() {
        String old = signer(first.getPrivate(), first.getPublic()).sign(ticket);
        KeyPair second = keys();
        assertThat(signer(second.getPrivate(), second.getPublic(), base64(first.getPublic())).verify(old)).contains(ticket);
        assertThat(signer(second.getPrivate(), second.getPublic()).verify(old)).isEmpty();
    }

    @Test
    void refusesToStartWithKeysThatDoNotMatch() {
        assertThatThrownBy(() -> signer(first.getPrivate(), keys().getPublic())).hasMessageContaining("does not belong");
    }
}
