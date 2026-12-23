package com.ticketing.dashboard.internal;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.errors.StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafkaStreams;
import org.springframework.kafka.config.StreamsBuilderFactoryBeanConfigurer;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin.NewTopics;

import com.ticketing.shared.Topics;

@Configuration
@EnableKafkaStreams
class DashboardConfig {

    private static final Logger log = LoggerFactory.getLogger(DashboardConfig.class);
    private static final int PARTITIONS = 3;
    private static final Duration RESTART_AFTER = Duration.ofSeconds(3);

    /** Một luồng chết vì lỗi lạ thì thay luồng mới. Message không đọc được thì ghi log rồi bỏ qua (cấu hình ở application-dashboard.yaml). */
    @Bean
    StreamsBuilderFactoryBeanConfigurer replaceDeadThreads() {
        return factory -> factory.setStreamsUncaughtExceptionHandler(e -> StreamThreadExceptionResponse.REPLACE_THREAD);
    }

    /**
     * Có lỗi mà thay luồng không cứu được, ví dụ topic bị tạo lại nên không khớp với bảng trên đĩa: Streams xoá bảng đó rồi dừng hẳn ở ERROR,
     * còn tiến trình vẫn sống nên không ai khởi động lại nó. Bật lại thì nó đọc lại từ Kafka.
     */
    @Bean
    StreamsBuilderFactoryBeanConfigurer restartAfterFatalError() {
        return factory -> factory.setStateListener((now, before) -> {
            if (now == KafkaStreams.State.ERROR) {
                log.error("Kafka Streams stopped, starting it again in {}", RESTART_AFTER);
                CompletableFuture.delayedExecutor(RESTART_AFTER.toMillis(), TimeUnit.MILLISECONDS).execute(() -> {
                    if (factory.isRunning()) { // service đang tắt thì thôi
                        factory.stop();
                        factory.start();
                    }
                });
            }
        });
    }

    /**
     * Tạo trước cả topic của Debezium, vì Streams không khởi động được khi thiếu. Mọi topic đều compact: giữ dòng mới nhất của mỗi khoá, nên
     * dựng lại dashboard từ đầu chỉ cần Kafka, không phải đọc lại DB.
     */
    @Bean
    NewTopics dashboardTopics(Topics topics) {
        return new NewTopics(Stream.of(DashboardTopology.FACTS, DashboardTopology.REFERENCES, DashboardTopology.VIEWS)
                .flatMap(names -> names.stream().map(name -> TopicBuilder.name(topics.name(name))
                        .partitions(names == DashboardTopology.REFERENCES ? 1 : PARTITIONS).replicas(1)
                        .config(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT).build()))
                .toArray(NewTopic[]::new));
    }
}
