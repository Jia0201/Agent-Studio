package io.agentstudio.observability.persistence;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.observability.config.ObservabilityProperties;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class TelemetrySecretsTest {
    @Test
    void redactUriCredentialsWithoutRedactingNormalText() {
        String value = "x".repeat(100_000);
        assertSame(value, TelemetrySecrets.protect("message", value));
        assertEquals("[REDACTED]", TelemetrySecrets.protect(
                "message", "connection failed at mysql+tls://:" + UUID.randomUUID() + "@db.invalid"));
        assertEquals("[REDACTED]", TelemetrySecrets.protect(
                "message", "https://service:" + UUID.randomUUID() + "@upstream.invalid/v1"));
    }

    @Test
    void nestedSecretsNeverReachRowsEvenWhenPiiFilteringIsOff() {
        var settings = new ObservabilityProperties();
        settings.setNodeId(201);
        settings.setRedactPii(false);
        String marker = UUID.randomUUID().toString();
        var fields = FieldTreeCodec.flatten("t", "space", "trace", 7,
                Map.of("nested", List.of(Map.of("http.headers.x-api-key", marker),
                                Map.of("key", "authorization", "value", marker),
                                "{\"password\":\"" + marker + "\"}", "Bearer " + marker),
                        "token_count", 0, "cached", false), new SnowflakeIdGenerator(settings));
        assertTrue(fields.stream().noneMatch(row -> marker.equals(row.getFieldValue())
                || String.valueOf(row.getFieldValue()).contains(marker)));
        var result = FieldTreeCodec.rebuild(fields).get(7L);
        assertEquals(0L, result.get("token_count"));
        assertEquals(false, result.get("cached"));
        assertTrue(result.toString().contains("[REDACTED]"));
        fields.get(0).setWorkspaceId("foreign");
        assertThrows(IllegalArgumentException.class, () -> FieldTreeCodec.rebuild(fields));
    }

    @Test
    void protectOldRowsWithoutChangingTheirContents() {
        var settings = new ObservabilityProperties();
        settings.setNodeId(201);
        var fields = FieldTreeCodec.flatten("t", "space", "trace", 11, Map.of("data", "before"),
                new SnowflakeIdGenerator(settings));
        String marker = "Bearer " + UUID.randomUUID();
        fields.get(0).setFieldValue(marker);
        assertEquals("[REDACTED]", FieldTreeCodec.rebuild(fields).get(11L).get("data"));
        assertEquals(marker, fields.get(0).getFieldValue());
    }
}
