package com.ticketing.region.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.HandlerInterceptor;

import com.ticketing.region.Peers;
import com.ticketing.shared.BusinessException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** {@code /internal/region/**} chỉ nhận lời gọi của app thuộc cụm khác. Cửa vào cũng không chuyển {@code /internal/**} từ ngoài vào. */
record RegionToken(String token) implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String given = request.getHeader(Peers.TOKEN_HEADER);
        if (given == null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "internal-only", "This API is for other cells only");
        }
        return true;
    }
}
