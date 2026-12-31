package com.ticketing.shared;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Monolith không có gateway đứng trước, nên tự đếm số request đang xử lý và từ chối ngay phần dư (ADR-0016 mục 12). Không có nó thì hàng nghìn
 * request cùng xếp hàng chờ kết nối database: người đang trả tiền phải đợi sau cả đám đông, và đông nữa thì JVM hết heap.
 * <p>
 * Người đã giữ được vé có chỗ riêng, đám đông không lấn vào được. Bản tách làm việc này ở {@code infra/gateway/nginx.conf}: đổi cách chia nhóm thì đổi cả hai nơi.
 */
@Configuration(proxyBeanMethods = false)
class InFlightLimit implements WebMvcConfigurer, AsyncHandlerInterceptor {

    private static final String LANE = InFlightLimit.class.getName() + ".lane";

    /** Checkout, trả tiền, đơn, vé, soát vé, admin. Đường dẫn mới không có ở đây thì thuộc về đám đông. */
    static final Set<String> MEMBER_PATHS = Set.of("/api/holds/", "/api/orders/", "/api/payments/", "/api/tickets/", "/api/gate/", "/api/transfers/",
            "/api/resale/orders/", "/api/resale/listings/{listingId}/orders", "/api/performances/{performanceId}/resale/orders", "/api/admin/");
    /** mock-* đóng vai hệ thống bên ngoài và được chính app gọi giữa một request đã có chỗ; /internal là vùng khác gọi sang. */
    static final Set<String> NOT_COUNTED = Set.of("/mock-", "/internal/");

    private final Lane crowd;
    private final Lane members;
    private final MeterRegistry meters;

    InFlightLimit(InFlightProperties props, MeterRegistry meters) {
        this.meters = meters;
        this.crowd = new Lane("crowd", props.crowd(), new AtomicInteger());
        this.members = new Lane("members", props.members(), new AtomicInteger());
        for (Lane lane : List.of(crowd, members)) {
            meters.gauge("ticketing.in-flight", Tags.of("lane", lane.name), lane.inFlight);
        }
    }

    /** @param limit 0 = không giới hạn */
    private record Lane(String name, int limit, AtomicInteger inFlight) {

        boolean enter() {
            if (inFlight.incrementAndGet() > limit && limit > 0) {
                inFlight.decrementAndGet();
                return false;
            }
            return true;
        }
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).order(-20); // trước mọi interceptor khác: bị từ chối thì không được tốn gì thêm
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (request.getDispatcherType() != DispatcherType.REQUEST) {
            return true; // SSE kết thúc, hay trang lỗi: vẫn là request cũ
        }
        String pattern = (String) request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (startsWithAny(pattern, NOT_COUNTED)) {
            return true;
        }
        Lane lane = startsWithAny(pattern, MEMBER_PATHS) ? members : crowd;
        if (!lane.enter()) {
            meters.counter("ticketing.in-flight.rejected", "lane", lane.name).increment();
            response.setHeader(HttpHeaders.RETRY_AFTER, "1");
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "too-busy", "Too many requests at the moment, retry shortly");
        }
        request.setAttribute(LANE, lane);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception e) {
        leave(request);
    }

    /** SSE đã mở xong: từ đây nó không tốn luồng hay kết nối database, và có giới hạn riêng ({@code inventory.seats.max-viewers}). */
    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        leave(request);
    }

    private static void leave(HttpServletRequest request) {
        if (request.getAttribute(LANE) instanceof Lane lane) {
            request.removeAttribute(LANE);
            lane.inFlight.decrementAndGet();
        }
    }

    static boolean startsWithAny(String pattern, Set<String> prefixes) {
        return pattern != null && prefixes.stream().anyMatch(pattern::startsWith);
    }
}
