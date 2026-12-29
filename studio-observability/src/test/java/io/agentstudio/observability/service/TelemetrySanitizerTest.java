package io.agentstudio.observability.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.model.ObsDomainModels.SpanEvent;
import io.agentstudio.observability.persistence.ObsEntities.ObsDetailRow;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

class TelemetrySanitizerTest {
    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void protectsEventNamesIndependentlyOfAttributeCapture(boolean capture, boolean turn) {
        var properties = new ObservabilityProperties();
        properties.setCaptureContent(capture);
        properties.setMaxPayloadChars(32);
        var sanitizer = new TelemetrySanitizer(properties, new RedactionService(new ObjectMapper()));
        var span = new SpanData();
        if (turn) span.turnQuery = "sample";
        span.events.add(new SpanEvent("step Bearer synthetic-example", 1, Map.of("stage", "start")));
        span.events.add(new SpanEvent("user sample@example.org", 2, Map.of()));
        span.events.add(new SpanEvent("a".repeat(30) + "🚀end", 3, Map.of()));
        // Only ordinary spans carry their content in the stored fields. Turn text is transient.
        var inputs = turn ? List.of(span) : List.of(span, TelemetrySanitizer.toSpanData(new ObsDetailRow(), span.toApiMap()));
        for (var data : inputs) {
            sanitizer.sanitizeSpan(data);
            assertEquals("step [REDACTED]", data.events.get(0).name);
            assertEquals("user [REDACTED_EMAIL]", data.events.get(1).name);
            assertEquals("a".repeat(30) + "…", data.events.get(2).name);
            assertEquals(capture && !turn ? Map.of("stage", "start") : Map.of(), data.events.get(0).attributes);
            assertEquals(2, data.redactedFields);
        }
    }
}
