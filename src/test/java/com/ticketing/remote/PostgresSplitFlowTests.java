package com.ticketing.remote;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.support.GenericApplicationContext;

import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

/**
 * Chiến lược mặc định. Ở bản tách, mọi đường trả vé do inventory tự mở transaction nên cũng tự COMMIT cùng câu trả kho. Các service ở đây có bật theo vết (ADR-0029),
 * nên mọi test của lớp cha cũng kiểm tra rằng theo vết không làm hỏng gì.
 */
class PostgresSplitFlowTests extends SplitFlowTests {

    private record Seen(String service, SpanData span) {
    }

    private final Queue<Seen> spans = new ConcurrentLinkedQueue<>();

    PostgresSplitFlowTests() {
        super("V2B_COMMIT_TOGETHER");
    }

    @Override
    protected void prepare(String service, GenericApplicationContext context) {
        TestPropertyValues.of("management.opentelemetry.enabled=true", "management.opentelemetry.tracing.export.schedule-delay=100ms",
                "management.tracing.export.otlp.enabled=false").applyTo(context);
        context.registerBean("spanCollector", SpanExporter.class, () -> new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> batch) {
                batch.forEach(s -> spans.add(new Seen(service, s)));
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        });
    }

    private List<Seen> traceOf(Seen seen) {
        return spans.stream().filter(s -> s.span().getTraceId().equals(seen.span().getTraceId())).toList();
    }

    private static boolean sql(Seen s, String service, String text) {
        return s.service().equals(service) && s.span().getAttributes().asMap().values().stream().anyMatch(v -> v.toString().contains(text));
    }

    /** Webhook → outbox → Kafka → inventory bán vé → Kafka → core chốt đơn: ba lần đổi luồng, hai lần đổi service, một vết. */
    @Test
    void oneTraceFollowsThePaymentThroughKafka() {
        spans.clear();
        buyOne();
        await("the whole payment is one trace", () -> spans.stream().filter(s -> s.span().getKind() == SpanKind.SERVER && s.span().getName().contains("webhooks"))
                .map(this::traceOf).anyMatch(trace -> trace.stream().anyMatch(s -> s.span().getName().equals("outbox"))
                        && trace.stream().anyMatch(s -> sql(s, "inventory", "UPDATE hold"))
                        && trace.stream().anyMatch(s -> s.service().equals("core") && s.span().getKind() == SpanKind.CONSUMER)));
        // Checkout hỏi sang inventory qua HTTP
        assertThat(spans.stream().filter(s -> s.service().equals("core") && s.span().getName().contains("checkout")).map(this::traceOf))
                .anySatisfy(trace -> assertThat(trace).anyMatch(s -> s.service().equals("inventory") && s.span().getKind() == SpanKind.SERVER));
        // Job nền không tự mở vết
        assertThat(spans.stream().filter(s -> !s.span().getParentSpanContext().isValid()).map(s -> s.span().getKind())).containsOnly(SpanKind.SERVER);
    }
}
