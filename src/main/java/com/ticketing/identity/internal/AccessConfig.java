package com.ticketing.identity.internal;

import java.util.Set;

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

    /** POST tới đây là lấy vé, hoặc lấy một chỗ trong hàng chờ vé. */
    private static final String[] TAKES_TICKETS = { "/api/performances/*/holds", "/api/performances/*/queue", "/api/sale-phases/*/access",
            "/api/sale-phases/*/registration", "/api/resale/listings/*/orders", "/api/performances/*/resale/orders", "/api/transfers/*/accept" };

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
            // mock-gateway và mock-mail giả lập hệ thống ngoài; điều khiển chúng và đọc thư của mọi người là việc của admin
            registry.addInterceptor(new RoleOnly("ADMIN")).addPathPatterns("/api/admin/**", "/mock-gateway/config", "/mock-mail/config",
                    "/mock-mail/inbox").order(0);
            registry.addInterceptor(new RoleOnly("GATE", "ADMIN")).addPathPatterns("/api/gate/**").order(0);
            registry.addInterceptor(new VerifiedOnly()).addPathPatterns(TAKES_TICKETS).order(0);
        }
        registry.addInterceptor(limiter).addPathPatterns("/api/**").order(20);
    }

    /** Một người dùng nhiều tài khoản thì phải có bấy nhiêu hộp thư thật (ADR-0015 mục 6). Chưa đăng nhập thì để controller trả lời. */
    private static final class VerifiedOnly implements HandlerInterceptor {

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            if (request.getMethod().equals("POST") && Boolean.FALSE.equals(request.getAttribute(IdentityFilter.VERIFIED_ATTRIBUTE))) {
                throw new BusinessException(HttpStatus.FORBIDDEN, "email-not-verified", "Verify your email first");
            }
            return true;
        }
    }

    private record RoleOnly(Set<String> allowed) implements HandlerInterceptor {

        RoleOnly(String... roles) {
            this(Set.of(roles));
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            Object role = request.getAttribute(IdentityFilter.ROLE_ATTRIBUTE);
            if (role == null) {
                throw BusinessException.unauthenticated("Sign in first");
            }
            if (!(role instanceof String r) || !allowed.contains(r)) {
                throw allowed.contains("GATE") ? new BusinessException(HttpStatus.FORBIDDEN, "gate-only", "This needs a gate scanner account")
                        : new BusinessException(HttpStatus.FORBIDDEN, "admin-only", "This needs an admin account");
            }
            return true;
        }
    }
}
