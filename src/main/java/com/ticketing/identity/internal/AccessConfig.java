package com.ticketing.identity.internal;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.ticketing.identity.ForOrganizers;
import com.ticketing.identity.OrganizerLookup;
import com.ticketing.identity.OrganizerScope;
import com.ticketing.shared.BusinessException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Interceptor chứ không phải filter: đường dẫn được so theo đúng cách Spring chọn controller, nên không lách được bằng cách viết khác. */
@Configuration(proxyBeanMethods = false)
class AccessConfig implements WebMvcConfigurer {

    /** POST tới đây là lấy vé, lấy một chỗ trong hàng chờ vé, hoặc nhận việc theo lời mời gửi tới email. */
    private static final String[] TAKES_TICKETS = { "/api/performances/*/holds", "/api/performances/*/queue", "/api/sale-phases/*/access",
            "/api/sale-phases/*/registration", "/api/resale/listings/*/orders", "/api/performances/*/resale/orders", "/api/transfers/*/accept", "/api/auth/invites/*/accept" };

    private final IdentityProperties props;
    private final RateLimiter limiter;
    private final ObjectProvider<OrganizerLookup> lookup;

    AccessConfig(IdentityProperties props, RateLimiter limiter, ObjectProvider<OrganizerLookup> lookup) {
        this.props = props;
        this.lookup = lookup;
        this.limiter = limiter;
        if (props.trustUserHeader()) {
            LoggerFactory.getLogger(AccessConfig.class)
                    .warn("DEV MODE: anyone can act as any user or admin (ticketing.identity.trust-user-header=true)");
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        if (!props.trustUserHeader()) {
            // ORGANIZER thì chỉ các API có @ForOrganizers, với sự kiện của mình (ADR-0031).
            // mock-gateway và mock-mail giả lập hệ thống ngoài; điều khiển chúng và đọc thư của mọi người là việc của admin
            registry.addInterceptor(new ManagersOnly(false)).addPathPatterns("/api/admin/**", "/mock-gateway/config", "/mock-mail/config",
                    "/mock-mail/inbox").order(0);
            registry.addInterceptor(new ManagersOnly(true)).addPathPatterns("/api/gate/**").order(0);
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

    /** Controller hỏi {@link OrganizerScope} thì nhận đúng giới hạn của người gọi. Không rõ người gọi là ai thì ném lỗi, không coi là admin. */
    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.getParameterType() == OrganizerScope.class;
            }

            @Override
            public OrganizerScope resolveArgument(MethodParameter parameter, ModelAndViewContainer mav, NativeWebRequest web, WebDataBinderFactory binder) {
                return scope(web.getNativeRequest(HttpServletRequest.class)).orElseThrow(() -> new IllegalStateException("No role checked this request"));
            }
        });
    }

    /** @return rỗng nếu người này không quản lý gì */
    private Optional<OrganizerScope> scope(HttpServletRequest request) {
        boolean admin = "ADMIN".equals(request.getAttribute(IdentityFilter.ROLE_ATTRIBUTE));
        if (admin && !props.trustUserHeader() && !Boolean.TRUE.equals(request.getAttribute(IdentityFilter.TWO_FACTOR_ATTRIBUTE))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "two-factor-not-set-up", "Admins have to turn on two-factor sign-in first"); // ADR-0032
        }
        if (admin || props.trustUserHeader()) {
            return Optional.of(OrganizerScope.EVERYTHING);
        }
        boolean gate = "GATE".equals(request.getAttribute(IdentityFilter.ROLE_ATTRIBUTE));
        if (!gate && !"ORGANIZER".equals(request.getAttribute(IdentityFilter.ROLE_ATTRIBUTE))) {
            return Optional.empty();
        }
        if (request.getAttribute(IdentityFilter.ORGANIZER_ATTRIBUTE) instanceof Long organizer) {
            return Optional.of(OrganizerScope.of(organizer, lookup::getObject));
        }
        return gate ? Optional.of(OrganizerScope.EVERYTHING) : Optional.empty();
    }

    /** @param gate API của máy quét: tài khoản GATE cũng vào được */
    private final class ManagersOnly implements HandlerInterceptor {

        private final boolean gate;

        ManagersOnly(boolean gate) {
            this.gate = gate;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            Object role = request.getAttribute(IdentityFilter.ROLE_ATTRIBUTE);
            if (role == null) {
                throw BusinessException.unauthenticated("Sign in first");
            }
            var scope = gate || !role.equals("GATE") ? scope(request) : Optional.<OrganizerScope>empty();
            if (scope.isPresent() && (!scope.get().limited() || check(scope.get(), request, handler))) {
                return true;
            }
            throw gate ? new BusinessException(HttpStatus.FORBIDDEN, "gate-only", "This needs a gate scanner account")
                    : new BusinessException(HttpStatus.FORBIDDEN, "admin-only", "This needs an admin account");
        }

        /** @return false nếu API này không dành cho ban tổ chức */
        private boolean check(OrganizerScope scope, HttpServletRequest request, Object handler) {
            var mark = handler instanceof HandlerMethod m ? m.getMethodAnnotation(ForOrganizers.class) : null;
            if (mark == null) {
                return false;
            }
            var ids = OwnedIds.in((Map<?, ?>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE));
            ids.forEach(scope::require);
            if (ids.isEmpty() && !mark.shared() && !OwnedIds.asksItself((HandlerMethod) handler)) {
                throw new IllegalStateException("Nothing checks who owns what " + handler + " touches");
            }
            return true;
        }
    }
}
