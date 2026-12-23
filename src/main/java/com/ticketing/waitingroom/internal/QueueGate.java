package com.ticketing.waitingroom.internal;

import java.time.Clock;
import java.util.Map;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.ticketing.shared.BusinessException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Chặn giữ vé khi chưa qua phòng chờ. Chạy trước rate limit vì rẻ hơn. */
@Configuration(proxyBeanMethods = false)
class QueueGate implements WebMvcConfigurer, HandlerInterceptor {

    private final Rooms rooms;
    private final QueuePass passes;
    private final Clock clock;

    QueueGate(Rooms rooms, QueuePass passes, Clock clock) {
        this.rooms = rooms;
        this.passes = passes;
        this.clock = clock;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/performances/*/holds").order(10);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!HttpMethod.POST.matches(request.getMethod())) {
            return true;
        }
        long performanceId;
        long userId;
        try {
            var path = (Map<?, ?>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            performanceId = Long.parseLong((String) path.get("performanceId"));
            userId = Long.parseLong(request.getHeader("X-User-Id"));
        } catch (NumberFormatException e) {
            return true; // controller sẽ từ chối với lỗi rõ hơn
        }
        if (rooms.has(performanceId)
                && !passes.isValid(request.getHeader(QueuePass.HEADER), performanceId, userId, clock.instant())) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "queue-required", "Join the waiting room first");
        }
        return true;
    }
}
