package com.ticketing.shared;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Mọi mốc thời gian nghiệp vụ lấy từ đồng hồ server (HANDOFF §9), inject được để test. */
@Configuration(proxyBeanMethods = false)
class TimeConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
