package com.ticketing.identity.internal;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ticketing.rate-limit")
record RateLimitProperties(boolean enabled, List<Rule> rules) {

    enum Subject {
        USER, IP
    }

    /** @param endpoint method và đường dẫn y như khai báo ở controller, ví dụ {@code POST /api/auth/login} */
    record Rule(String endpoint, Subject by, int burst, double perSecond) {
        Rule {
            if (endpoint == null || by == null || burst <= 0 || perSecond <= 0) {
                throw new IllegalArgumentException("Invalid rate limit rule for " + endpoint);
            }
        }
    }
}
