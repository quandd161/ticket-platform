package com.ticketing.inventory.internal;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import com.ticketing.shared.Topics;

@Configuration(proxyBeanMethods = false)
@V3Only
class V3KafkaConfig {

    @Bean
    NewTopic reservationsTopic(Topics topics) {
        return TopicBuilder.name(topics.name(LedgerWriter.TOPIC)).partitions(3).replicas(1).build();
    }

    /** Thử lại mãi: mặc định của Spring Kafka là bỏ qua lô sau 10 lần, tức là mất hold khi DB chết vài giây. */
    @Bean
    ConcurrentKafkaListenerContainerFactory<String, String> ledgerListenerFactory(ConsumerFactory<String, String> consumers) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumers);
        factory.setCommonErrorHandler(new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS)));
        return factory;
    }
}
