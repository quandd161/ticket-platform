package com.ticketing.ticketing.internal;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param privateKey         khoá Ed25519 để ký vé: PKCS#8 DER, base64
 * @param publicKey          khoá công khai đi cùng: X.509 DER, base64
 * @param retiredPublicKeys  khoá cũ; vé đã phát bằng chúng vẫn vào cửa được
 */
@ConfigurationProperties("ticketing.tickets")
record TicketingProperties(String privateKey, String publicKey, List<String> retiredPublicKeys, boolean issuing, Duration issueInterval,
        int issueBatchSize) {

    TicketingProperties {
        retiredPublicKeys = retiredPublicKeys == null ? List.of() : retiredPublicKeys;
    }
}
