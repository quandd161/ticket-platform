package com.ticketing.shared;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Mỗi job {@code @Scheduled} một luồng. Mặc định của Spring khi bật virtual threads là chạy mọi job fixedDelay trên cùng một luồng:
 * sweeper dọn backlog lớn thì phòng chờ không cho ai vào, đơn không hết hạn, tiền không được đối soát.
 */
@Configuration
class SchedulingConfig implements SchedulingConfigurer {

    /** Không để làm Executor chung, nếu không Boot sẽ thôi tạo applicationTaskExecutor. */
    @Bean(defaultCandidate = false)
    ThreadPoolTaskScheduler jobScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("job-");
        return scheduler;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar jobs) {
        ThreadPoolTaskScheduler scheduler = jobScheduler();
        scheduler.setPoolSize(Math.max(1, jobs.getFixedDelayTaskList().size() + jobs.getFixedRateTaskList().size()
                + jobs.getCronTaskList().size()));
        jobs.setTaskScheduler(scheduler);
    }
}
