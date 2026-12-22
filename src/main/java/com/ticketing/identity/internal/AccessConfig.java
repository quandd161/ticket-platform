package com.ticketing.identity.internal;

import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.ticketing.shared.BusinessException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Interceptor chứ không phải filter: đường dẫn được so theo đúng cách Spring chọn controller, nên không lách được bằng cách viết khác. */
@Configuration(proxyBeanMethods = false)
class AccessConfig implements WebMvcConfigurer {

    private final IdentityProperties props;
    private final RateLimiter limiter;

    AccessConfig(IdentityProperties props, RateLimiter limiter) {
        this.props = props;
        this.limiter = limiter;
        if (props.trustUserHeader()) {
            LoggerFactory.getLogger(AccessConfig.class)
                    .warn("DEV MODE: anyone can act as any user or admin (ticketing.identity.trust-user-header=true)");
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (!props.trustUserHeader()) {
            // mock-gateway/config điều khiển cổng thanh toán giả lập, cũng là việc của admin
            registry.addInterceptor(new AdminOnly()).addPathPatterns("/api/admin/**", "/mock-gateway/config").order(0);
        }
        registry.addInterceptor(limiter).addPathPatterns("/api/**").order(20);
    }

    private static final class AdminOnly implements HandlerInterceptor {

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            Object role = request.getAttribute(IdentityFilter.ROLE_ATTRIBUTE);
            if (role == null) {
                throw BusinessException.unauthenticated("Sign in first");
            }
            if (!"ADMIN".equals(role)) {
                throw new BusinessException(HttpStatus.FORBIDDEN, "admin-only", "This needs an admin account");
            }
            return true;
        }
    }
}
