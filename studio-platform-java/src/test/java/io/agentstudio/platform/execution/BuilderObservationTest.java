package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BuilderObservationTest {
    private static final WorkspacePrincipal OWNER = new WorkspacePrincipal("tenant", "space", "user");
    private static final String SESSION = "00000000-0000-4000-8100-000000000001";

    @Test
    void internalSessionIsReadOnlyWithBoundedTitle() {
        var summary = summary("  " + "团".repeat(59) + "🚀 一");
        assertEquals("团".repeat(59) + "🚀", summary.path("title").asText());
        assertEquals("studio-internal-builder-v2", summary.path("agentId").asText());
        assertEquals("BUILDER_SESSION_READ_ONLY", summary.path("deleteBlockedReason").asText());
        assertTrue(summary.path("canDelete").isBoolean());
        assertFalse(summary.get("canDelete").booleanValue());
        assertTrue(summary.get("traceId").isNull());
        assertEquals("新建 Agent", summary("  ").path("title").asText());
    }

    @Test
    void debugFiltersBeforeTruncationAndDoesNotChangeTheSource() {
        var turns = JSON.createArrayNode();
        var turn = turns.addObject().put("input", "用户需求").put("runId", "r1")
                .put("reply", "Authorization: Bearer test-value");
        turn.putArray("summary").add("密钥=test-value");
        turn.putArray("agentSteps").addObject().put("seq", "123456789012345678").put("token", "test-value");
        turn.putArray("records").addObject().put("step", "tool").put("detail", "apiKey=test-value");
        var debug = BuilderObservation.debug(OWNER, SESSION, turns);
        assertFalse(debug.toString().contains("test-value"));
        assertEquals("123456789012345678", debug.at("/turns/0/agentSteps/0/seq").asText());
        assertEquals("[REDACTED]", debug.at("/turns/0/summary/0").asText());
        assertEquals("用户需求", debug.at("/turns/0/input").asText());
        assertEquals("tool", debug.at("/turns/0/records/0/step").asText());
        assertTrue(turn.toString().contains("test-value"));
        assertFalse(summary("sk-" + "Q".repeat(99)).path("title").asText().contains("QQ"));
    }

    private static JsonNode summary(String title) {
        return BuilderObservation.summary(OWNER, Map.of("session_id", SESSION, "title", title,
                "created_at", "2026-12-17T10:20:00Z", "started_at", 1L));
    }
}
