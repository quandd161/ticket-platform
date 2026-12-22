package com.ticketing.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

class SchedulingConfigTests {

    @EnableScheduling
    static class Jobs {

        final CountDownLatch stuck = new CountDownLatch(2);
        final CountDownLatch ticks = new CountDownLatch(3);

        @Scheduled(fixedDelay = 10)
        void slow() throws InterruptedException {
            stuck.countDown();
            Thread.sleep(60_000);
        }

        @Scheduled(fixedDelay = 10)
        void alsoSlow() throws InterruptedException {
            stuck.countDown();
            Thread.sleep(60_000);
        }

        @Scheduled(fixedDelay = 10)
        void tick() throws InterruptedException {
            stuck.await(); // chắc chắn hai job kia đang chiếm luồng
            ticks.countDown();
        }
    }

    @Test
    void slowJobsDoNotStopOtherJobs() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class, TaskSchedulingAutoConfiguration.class))
                .withPropertyValues("spring.threads.virtual.enabled=true")
                .withUserConfiguration(SchedulingConfig.class, Jobs.class)
                .run(context -> {
                    assertThat(context.getBean(Jobs.class).ticks.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(context).hasBean("applicationTaskExecutor");
                });
    }
}
