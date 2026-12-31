package com.ticketing.shared;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

/** Nối vết qua chỗ việc được ghi vào DB rồi luồng khác làm tiếp (ADR-0029). Không theo vết thì không làm gì. */
@Component
public class TraceLink {

    private static final String HEADER = "traceparent";

    private final ObjectProvider<Tracer> tracers;
    private final ObjectProvider<Propagator> propagators;

    TraceLink(ObjectProvider<Tracer> tracers, ObjectProvider<Propagator> propagators) {
        this.tracers = tracers;
        this.propagators = propagators;
    }

    /** Cất cùng với việc cần làm. @return null nếu request này không được theo vết */
    public String current() {
        Tracer tracer = tracers.getIfAvailable();
        Propagator propagator = propagators.getIfAvailable();
        Span span = tracer == null || propagator == null ? null : tracer.currentSpan();
        if (span == null || !Boolean.TRUE.equals(span.context().sampled())) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(span.context(), carrier, Map::put);
        return carrier.get(HEADER);
    }

    /** Làm việc đó như một phần của request đã cất ra {@code traceparent}. */
    public <T> T resume(String traceparent, String name, Supplier<T> work) {
        Tracer tracer = tracers.getIfAvailable();
        Propagator propagator = propagators.getIfAvailable();
        if (traceparent == null || tracer == null || propagator == null) {
            return work.get();
        }
        Span span = propagator.extract(Map.of(HEADER, traceparent), Map::get).name(name).start();
        try (var scope = tracer.withSpan(span)) {
            return work.get();
        } catch (RuntimeException e) {
            span.error(e);
            throw e;
        } finally {
            span.end();
        }
    }
}
