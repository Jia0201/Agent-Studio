package io.agentstudio.observability.service;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import java.util.List;
import org.junit.jupiter.api.Test;

final class RunWindowEvidenceTest {
    private static SpanData root(String source, String engine) {
        var span = new SpanData();
        span.kind = "agent";
        span.serviceName = "studio-agent-java";
        span.attributes.put("studio.observation_source", source);
        span.attributes.put("studio.engine", engine);
        span.attributes.put("studio.usage_captured", false);
        span.attributes.put("studio.run_status", "succeeded");
        span.attributes.put("studio.configuration_revision", "9007199254740993");
        span.attributes.put("studio.start_sequence", 3L);
        span.attributes.put("studio.end_sequence", 10L);
        span.attributes.put("private", "not exported");
        return span;
    }

    @Test
    void keepsOnlyWhitelistedRootEvidenceForEachGatewayRuntime() {
        for (String engine : List.of("agentscope-service-java-2.0.5", "pi-agent-java-0.1.0",
                "pi-coding-agent-1.10.0", "google-adk-java-1.16.0")) {
            var span = root("gateway_run_window", engine);
            var safe = ObservabilityIngestService.extractSafeWindowEvidence(span);
            assertEquals("gateway_run_window", safe.get("studio.observation_source"));
            assertEquals(engine, safe.get("studio.engine"));
            assertEquals("9007199254740993", safe.get("studio.configuration_revision"));
            assertEquals(false, safe.get("studio.usage_captured"));
            assertEquals(3L, safe.get("studio.start_sequence"));
            assertEquals(10L, safe.get("studio.end_sequence"));
            assertFalse(safe.containsKey("private"));
            assertFalse(safe.containsKey("studio.attempt_id"));
            span.parentSpanId = "parent";
            assertTrue(ObservabilityIngestService.extractSafeWindowEvidence(span).isEmpty());
        }
    }

    @Test
    void retainsOfficialVersionsAndRejectsMismatchedOrIncompleteEvidence() {
        for (String engine : List.of("agentscope-service-java-2.0.4", "agentscope-service-java-2.0.5")) {
            var span = root("official_run_window", engine);
            assertEquals(engine, ObservabilityIngestService.extractSafeWindowEvidence(span).get("studio.engine"));
        }
        for (var span : List.of(root("official_run_window", "pi-coding-agent-1.10.0"),
                root("official_run_window", "pi-agent-java-0.1.0"),
                root("official_run_window", "google-adk-java-1.16.0"),
                root("gateway_run_window", "agentscope-service-java-2.0.4"),
                root("gateway_run_window", "unknown"),
                root("other", "agentscope-service-java-2.0.5"))) {
            assertTrue(ObservabilityIngestService.extractSafeWindowEvidence(span).isEmpty());
        }
        for (String field : List.of("studio.observation_source", "studio.engine", "studio.run_status",
                "studio.configuration_revision", "studio.usage_captured")) {
            var span = root("gateway_run_window", "pi-coding-agent-1.10.0");
            span.attributes.remove(field);
            assertTrue(ObservabilityIngestService.extractSafeWindowEvidence(span).isEmpty());
        }
    }
}
