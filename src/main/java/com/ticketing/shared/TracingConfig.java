package com.ticketing.shared;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.observation.ServerRequestObservationContext;

import io.micrometer.observation.ObservationPredicate;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;

/** Theo vết request bằng OpenTelemetry (ADR-0029). Mặc định tắt, bật bằng {@code TRACING_ENABLED=true}. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("management.opentelemetry.enabled")
class TracingConfig {

    /** Chỉ request mới mở được một vết. Không thì mỗi vòng của mỗi job, vài chục lần một giây, là một vết có đủ các câu SQL của nó. */
    @Bean
    Sampler requestSampler(@Value("${management.tracing.sampling.probability}") double probability) {
        Sampler ratio = Sampler.traceIdRatioBased(probability);
        return Sampler.parentBased(new Sampler() {
            @Override
            public SamplingResult shouldSample(Context parent, String traceId, String name, SpanKind kind, Attributes attributes, List<LinkData> links) {
                return kind == SpanKind.SERVER ? ratio.shouldSample(parent, traceId, name, kind, attributes, links) : SamplingResult.drop();
            }

            @Override
            public String getDescription() {
                return "requests only, " + ratio.getDescription();
            }
        });
    }

    /** Prometheus và healthcheck hỏi vài giây một lần. */
    @Bean
    ObservationPredicate ignoreActuator() {
        return (name, context) -> !(context instanceof ServerRequestObservationContext request && request.getCarrier().getRequestURI().startsWith("/actuator"));
    }
}
