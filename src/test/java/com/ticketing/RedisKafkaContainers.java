package com.ticketing;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.redpanda.RedpandaContainer;

/** Chỉ test của v3 import, để các test khác không phải chờ hai container này. */
@TestConfiguration(proxyBeanMethods = false)
public class RedisKafkaContainers {

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redis() {
        return new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);
    }

    @Bean
    @ServiceConnection
    RedpandaContainer redpanda() {
        return newRedpanda();
    }

    /**
     * Mặc định mỗi Redpanda chiếm ~11.000 trong 65.536 suất AIO của cả máy, nên vài lớp test chạy song song là container không khởi động được
     * ("Could not setup Async I/O"). Giới hạn này đưa nó về ~2.000.
     */
    public static RedpandaContainer newRedpanda() {
        return new RedpandaContainer("docker.redpanda.com/redpandadata/redpanda:latest").withCommand("redpanda", "start", "--mode=dev-container",
                "--smp=1", "--memory=1G", "--max-networking-io-control-blocks=1000");
    }
}
