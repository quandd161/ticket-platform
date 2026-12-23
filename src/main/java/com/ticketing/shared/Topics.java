package com.ticketing.shared;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Tên topic Kafka thật = tiền tố + tên trong code. Hai hệ thống dùng chung một Kafka mà có DB riêng (monolith và bản tách service trên
 * cùng máy) phải khác tiền tố, nếu không bên này ghi sổ hold của bên kia.
 */
@ConfigurationProperties("ticketing.kafka")
public record Topics(@DefaultValue("") String topicPrefix) {

    /** Đặt trước tên topic trong {@code @KafkaListener}. */
    public static final String PREFIX = "${ticketing.kafka.topic-prefix}";

    public String name(String topic) {
        return topicPrefix + topic;
    }
}
