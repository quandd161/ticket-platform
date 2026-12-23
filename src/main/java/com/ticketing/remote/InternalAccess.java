package com.ticketing.remote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.ticketing.shared.BusinessException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** API nội bộ chỉ nhận lời gọi có khoá chung. Gateway cũng không chuyển {@code /internal/**} từ ngoài vào. */
@Configuration(proxyBeanMethods = false)
class InternalAccess implements WebMvcConfigurer, HandlerInterceptor {

    static final String HEADER = "X-Internal-Token";

    private final byte[] token;

    InternalAccess(RemoteProperties props) {
        this.token = props.token().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/internal/**").order(0);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String given = request.getHeader(HEADER);
        if (given == null || !MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "internal-only", "This API is for other services only");
        }
        return true;
    }
}
