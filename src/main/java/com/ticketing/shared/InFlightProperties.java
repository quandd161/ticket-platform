package com.ticketing.shared;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Số request được xử lý cùng lúc của từng nhóm, 0 = không giới hạn. */
@ConfigurationProperties("ticketing.in-flight")
record InFlightProperties(int crowd, int members) {
}
