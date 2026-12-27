package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.io.InterruptedIOException;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class TurnFilesTest {
    private ObjectNode file() {
        return JSON.createObjectNode().put("id", UUID.randomUUID().toString()).put("name", "报告.txt")
                .put("size", 3).put("sha256", "a".repeat(64));
    }

    private ObjectNode context(ObjectNode file) {
        var context = JSON.createObjectNode().put("runId", UUID.randomUUID().toString());
        context.putArray("attachments").add(file);
        return context;
    }

    @Test void expiredMediaBudgetStopsBeforeDispatchWithoutShorteningTheTurn() {
        var node = new SessionNode(Map.of("STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1:1",
                "STUDIO_PLATFORM_RESOURCE_TOKEN", "x".repeat(32)), "127.0.0.1");
        var files = new TurnFiles("tenant/space/user", "session", context(file().put("name", "report.pdf")));
        var call = new SessionCall();
        assertThrows(InterruptedIOException.class, () -> files.media(node, call, System.nanoTime() - 1));
        assertEquals(Long.MAX_VALUE, call.deadline());
        assertFalse(call.cancelled().get());
    }

    @Test void admissionExcludesContentAndCannotBeRescopedByModelArguments() {
        String session = "sbx_" + "1".repeat(32);
        var file = file();
        var context = context(file);
        var turn = new TurnFiles("tenant/space/user", session, context);
        assertEquals(context.get("runId").asText(), turn.runId());
        assertTrue(turn.prompt("read").contains(file.get("id").asText()));
        var args = JSON.createObjectNode().put("id", file.path("id").asText()).put("runId", turn.runId());
        assertThrows(SecurityException.class, () -> turn.invoke("studio_read_text", args, null, null));
        args.remove("runId");
        args.put("id", UUID.randomUUID().toString());
        assertThrows(SecurityException.class, () -> turn.invoke("studio_read_text", args, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new TurnFiles("tenant/space/user", session, context(file.put("contentBase64", "YWJj"))));
        assertFalse(turn.input(JSON.createObjectNode()).toString().contains("contentBase64"));
        assertThrows(IllegalArgumentException.class, () -> new TurnFiles("tenant/space/user", session,
                context(file()).put("runId", "unbound")));
    }

    @Test void plainTurnHasNoAuthorityAndResultsNeverBecomeUrls() {
        var plain = new TurnFiles("tenant/space/user", "session", null);
        var result = JSON.createObjectNode().put("output", "done");
        result.putArray("artifacts").add(file());
        assertFalse(plain.enabled());
        assertEquals("plain", plain.prompt("plain"));
        assertThrows(SecurityException.class, () -> plain.receive(result));
        var authorized = new TurnFiles("tenant/space/user", "session", context(file()));
        assertTrue(authorized.receive(result).contains("报告.txt"));
        assertEquals(result.get("artifacts"), authorized.output(JSON.createObjectNode()).get("generatedFiles"));
        ((ObjectNode) result.at("/artifacts/0")).put("url", "file:///private");
        assertThrows(IllegalArgumentException.class, () -> authorized.receive(result));
        assertFalse(authorized.output(JSON.createObjectNode()).toString().contains("file:"));
    }
}
