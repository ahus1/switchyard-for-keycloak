// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.proxy.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.junit.jupiter.api.Test;

/** The console format of the proxy and the controller shows the trace ID of the current span, and nothing outside a span. */
@QuarkusTest
@TestProfile(LogTraceIdTest.Profile.class)
class LogTraceIdTest {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("quarkus.otel.sdk.disabled", "false", "quarkus.otel.simple", "true", "quarkus.otel.metrics.exporter", "none");
        }
    }

    @ConfigProperty(name = "quarkus.log.console.format")
    String format;

    @Inject
    Tracer tracer;

    @Test
    void logLinesCarryTheTraceIdOfTheCurrentSpan() {
        List<String> lines = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            private final PatternFormatter formatter = new PatternFormatter(format);

            @Override
            public void publish(LogRecord record) {
                if (record instanceof ExtLogRecord ext && ext.getMessage().startsWith("trace-id-test")) {
                    lines.add(formatter.format(ext));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
        root.addHandler(handler);
        try {
            var log = org.jboss.logging.Logger.getLogger(LogTraceIdTest.class);
            Span span = tracer.spanBuilder("log").startSpan();
            try (Scope ignored = span.makeCurrent()) {
                log.info("trace-id-test inside");
            } finally {
                span.end();
            }
            log.info("trace-id-test outside");

            assertEquals(2, lines.size());
            assertTrue(lines.get(0).contains(" INFO  traceId=" + span.getSpanContext().getTraceId() + " ["), lines.get(0));
            assertTrue(lines.get(1).contains(" INFO  traceId= ["), lines.get(1));
        } finally {
            root.removeHandler(handler);
        }
    }
}
