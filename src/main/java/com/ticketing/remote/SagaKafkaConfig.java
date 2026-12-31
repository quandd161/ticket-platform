package com.ticketing.remote;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import com.ticketing.shared.Topics;

import tools.jackson.core.JacksonException;

@Configuration(proxyBeanMethods = false)
class SagaKafkaConfig {

    private static final int PARTITIONS = 3;

    @Bean
    KafkaAdmin.NewTopics sagaTopics(Topics topics) {
        return new KafkaAdmin.NewTopics(topic(topics.name(SagaMessages.COMMANDS)), topic(topics.name(SagaMessages.DECISIONS)));
    }

    private static NewTopic topic(String name) {
        return TopicBuilder.name(name).partitions(PARTITIONS).replicas(1).build();
    }

    /**
     * DB hay Kafka chết thì thử lại mãi. Message hỏng thì ghi log rồi bỏ qua, vì thử lại sẽ chặn mọi đơn nằm sau nó. Bỏ qua không làm mất đơn
     * nào: đơn đã có tiền mà chưa có câu trả lời sẽ được gửi lại lệnh, còn vé chưa trả thì sweeper thu khi hold hết hạn.
     */
    @Bean
    ConcurrentKafkaListenerContainerFactory<String, String> sagaListenerFactory(ConsumerFactory<String, String> consumers,
            @Value("${spring.kafka.listener.observation-enabled}") boolean observed) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumers);
        factory.setConcurrency(PARTITIONS);
        factory.getContainerProperties().setObservationEnabled(observed);
        var errors = new DefaultErrorHandler(new FixedBackOff(500, FixedBackOff.UNLIMITED_ATTEMPTS));
        errors.addNotRetryableExceptions(JacksonException.class);
        factory.setCommonErrorHandler(errors);
        return factory;
    }
}
