package com.platform.bpm.core.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;

/**
 * Propagates W3C traceparent headers across transactional outbox rows and Java 21 Virtual Threads.
 */
@Component
public class TraceContextHelper {

    private static final ScopedValue<String> CURRENT_TRACEPARENT = ScopedValue.newInstance();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Tracer tracer;

    public TraceContextHelper(ObjectProvider<Tracer> tracerProvider) {
        this.tracer = tracerProvider.getIfAvailable();
    }

    public String currentTraceparent() {
        if (CURRENT_TRACEPARENT.isBound()) {
            return CURRENT_TRACEPARENT.get();
        }
        if (tracer != null && tracer.currentSpan() != null) {
            TraceContext ctx = tracer.currentSpan().context();
            String traceId = normalizeHex(ctx.traceId(), 32);
            String spanId = normalizeHex(ctx.spanId(), 16);
            String flags = Boolean.TRUE.equals(ctx.sampled()) ? "01" : "00";
            return "00-" + traceId + "-" + spanId + "-" + flags;
        }
        return generateTraceparent();
    }

    public void runInChildSpan(String parentTraceparent, String spanName, Map<String, String> tags, Runnable action) {
        String traceId = extractTraceId(parentTraceparent);
        String childSpanId = randomHex(8);
        String childTraceparent = "00-" + traceId + "-" + childSpanId + "-01";

        ScopedValue.where(CURRENT_TRACEPARENT, childTraceparent).run(() -> {
            String prevTraceId = MDC.get("traceId");
            String prevSpanId = MDC.get("spanId");
            MDC.put("traceId", traceId);
            MDC.put("spanId", childSpanId);
            Span span = null;
            try {
                if (tracer != null) {
                    span = tracer.nextSpan().name(spanName);
                    if (tags != null) {
                        tags.forEach(span::tag);
                    }
                    span.start();
                    try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
                        action.run();
                    }
                } else {
                    action.run();
                }
            } finally {
                if (span != null) {
                    span.end();
                }
                restoreMdc("traceId", prevTraceId);
                restoreMdc("spanId", prevSpanId);
            }
        });
    }

    private String generateTraceparent() {
        return "00-" + randomHex(16) + "-" + randomHex(8) + "-01";
    }

    private String extractTraceId(String traceparent) {
        if (traceparent != null) {
            String[] parts = traceparent.split("-");
            if (parts.length >= 4 && parts[1].length() == 32) {
                return parts[1];
            }
        }
        return randomHex(16);
    }

    private String randomHex(int numBytes) {
        byte[] bytes = new byte[numBytes];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private String normalizeHex(String raw, int expectedLength) {
        if (raw == null || raw.isBlank()) {
            return randomHex(expectedLength / 2);
        }
        if (raw.length() == expectedLength) {
            return raw;
        }
        if (raw.length() > expectedLength) {
            return raw.substring(raw.length() - expectedLength);
        }
        return "0".repeat(expectedLength - raw.length()) + raw;
    }

    private void restoreMdc(String key, String previous) {
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }
}
