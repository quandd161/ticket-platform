package com.ticketing.identity.internal;

import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import com.ticketing.shared.BusinessException;

import org.springframework.beans.factory.annotation.Qualifier;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

/** Đổi {@code Authorization: Bearer} thành {@code X-User-Id}. Header X-User-Id do client tự gửi bị bỏ, trừ khi cấu hình tin nó. */
@Component
public class IdentityFilter extends OncePerRequestFilter {

    static final String USER_HEADER = "X-User-Id";
    static final String ROLE_ATTRIBUTE = IdentityFilter.class.getName() + ".role";
    static final String ORGANIZER_ATTRIBUTE = IdentityFilter.class.getName() + ".organizer";
    static final String VERIFIED_ATTRIBUTE = IdentityFilter.class.getName() + ".verified";
    /** Hằng số để dùng được trong annotation. */
    static final String TWO_FACTOR_ATTRIBUTE = "com.ticketing.identity.two-factor";

    private final Tokens tokens;
    private final EndedSessionCache ended;
    private final IdentityProperties props;
    private final HandlerExceptionResolver errors;

    IdentityFilter(Tokens tokens, EndedSessionCache ended, IdentityProperties props, @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.tokens = tokens;
        this.ended = ended;
        this.props = props;
        this.errors = errors;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization == null) {
            chain.doFilter(props.trustUserHeader() ? request : new WithUser(request, null), response);
            return;
        }
        Tokens.Identity who;
        try {
            if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw BusinessException.unauthenticated("Only Bearer tokens are supported");
            }
            who = tokens.verify(authorization.substring(7).strip());
            if (ended.ended(who)) {
                throw BusinessException.unauthenticated("This session has ended, sign in again");
            }
        } catch (BusinessException e) {
            errors.resolveException(request, response, null, e); // cùng định dạng lỗi với controller
            return;
        }
        request.setAttribute(ROLE_ATTRIBUTE, who.role());
        request.setAttribute(ORGANIZER_ATTRIBUTE, who.organizerId());
        request.setAttribute(VERIFIED_ATTRIBUTE, who.verified());
        request.setAttribute(TWO_FACTOR_ATTRIBUTE, who.twoFactor());
        chain.doFilter(new WithUser(request, Long.toString(who.userId())), response);
    }

    /** @param userId null = ẩn header */
    private static final class WithUser extends HttpServletRequestWrapper {

        private final String userId;

        WithUser(HttpServletRequest request, String userId) {
            super(request);
            this.userId = userId;
        }

        @Override
        public String getHeader(String name) {
            return USER_HEADER.equalsIgnoreCase(name) ? userId : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return USER_HEADER.equalsIgnoreCase(name) ? Collections.enumeration(userId == null ? List.of() : List.of(userId))
                    : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            Set<String> names = new LinkedHashSet<>(Collections.list(super.getHeaderNames()));
            names.removeIf(USER_HEADER::equalsIgnoreCase);
            if (userId != null) {
                names.add(USER_HEADER);
            }
            return Collections.enumeration(names);
        }
    }
}
