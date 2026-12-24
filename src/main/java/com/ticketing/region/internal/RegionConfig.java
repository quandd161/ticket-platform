package com.ticketing.region.internal;

import java.lang.reflect.Method;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.TaskManagementConfigUtils;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.ticketing.region.DatabaseRole;
import com.ticketing.region.RegionProperties;
import com.ticketing.region.RunsOnStandby;
import com.ticketing.shared.BusinessException;
import com.ticketing.shared.Ids;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Configuration(proxyBeanMethods = false)
class RegionConfig implements WebMvcConfigurer {

    private final RegionProperties props;
    private final ObjectProvider<DatabaseRole> role;

    RegionConfig(RegionProperties props, ObjectProvider<DatabaseRole> role, Environment env) {
        // v3 giữ kho ở Redis, bản tách giữ lệnh ở Kafka: cả hai không được sao chép sang vùng kia, nên chuyển vùng là lệch kho
        if (props.enabled() && (!"monolith".equals(env.getProperty("ticketing.service")) || "V3_REDIS_KAFKA".equals(env.getProperty("ticketing.inventory.ga-strategy")))) {
            throw new IllegalStateException("Multiple regions need ticketing.service=monolith and a ga-strategy that keeps the stock in Postgres");
        }
        this.props = props;
        this.role = role;
        Ids.useCell(props.cell());
    }

    /** Thay cho {@code @EnableScheduling}: job chỉ chạy khi database là chủ, trừ khi có {@link RunsOnStandby}. */
    @Bean(name = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)
    static ScheduledAnnotationBeanPostProcessor scheduledProcessor(ObjectProvider<DatabaseRole> role) {
        return new ScheduledAnnotationBeanPostProcessor() {
            @Override
            protected Runnable createRunnable(Object target, Method method, String qualifier) {
                Runnable job = super.createRunnable(target, method, qualifier);
                if (method.isAnnotationPresent(RunsOnStandby.class)) {
                    return job;
                }
                return new Runnable() {
                    @Override
                    public void run() {
                        if (role.getObject().isPrimary()) {
                            job.run();
                        }
                    }

                    @Override
                    public String toString() {
                        return job.toString();
                    }
                };
            }
        };
    }

    /** Bản sao nhận schema qua sao chép, không tự migrate. */
    @Bean
    FlywayMigrationStrategy migrateOnlyPrimary() {
        return flyway -> {
            if (!props.enabled() || !StandbyDatabase.is(flyway.getConfiguration().getDataSource())) {
                flyway.migrate();
            }
        };
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (props.enabled()) {
            registry.addInterceptor(new HandlerInterceptor() {
                /** Cửa vào gửi nhầm, hoặc đang giữa lúc chuyển vùng. Client gửi lại là được: chưa có gì được làm. */
                @Override
                public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                    if (!request.getMethod().equals("GET") && !request.getMethod().equals("HEAD") && !request.getRequestURI().startsWith("/internal/")
                            && !role.getObject().isPrimary()) {
                        throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "read-only-region", "This region only has a copy of the data, retry shortly");
                    }
                    return true;
                }
            }).order(-10);
            registry.addInterceptor(new RegionToken(props.token())).addPathPatterns("/internal/region/**").order(-9);
        }
    }
}
