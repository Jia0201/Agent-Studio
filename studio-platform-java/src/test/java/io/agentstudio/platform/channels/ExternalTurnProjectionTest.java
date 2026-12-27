package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class ExternalTurnProjectionTest {
    private static final String RUN = UUID.randomUUID().toString();
    private static final String RUNTIME = "exec_" + "a".repeat(32);
    private final ObjectNode link = JSON.createObjectNode().put("id", "session")
            .put("officialRuntimeSessionId", RUNTIME).put("officialSessionId", RUNTIME)
            .put("engine", "agentscope-service-java-2.0.5");
    private final ObjectNode receipt = JSON.createObjectNode().put("runId", RUN)
            .put("inputEventSeq", "1").put("inputEventId", "event-1");
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final AtomicInteger checks = new AtomicInteger();

    private static ObjectNode frame(int seq, String type) {
        var node = JSON.createObjectNode().put("seq", Integer.toString(seq))
                .put("id", "event-" + seq).put("type", type);
        node.putObject("payload").put("run_id", RUN);
        return node;
    }

    private ExternalTurnProjection start(String after, ByteArrayOutputStream output) throws Exception {
        var view = new ExternalTurnProjection(link, JSON.createObjectNode(), receipt, RUN, after,
                output, checks::incrementAndGet);
        var user = frame(1, "user.message");
        user.withObject("/payload").put("isolation", "execution").putArray("attachments")
                .addObject().put("name", "in.txt").put("storageKey", "private");
        view.accept(user, null);
        assertEquals("running", view.accept(frame(2, "session.run_started"), null).path("status").asText());
        return view;
    }

    @Test
    void projectsOnlyRootMessagesAndReturnsAllowlistedFileMetadata() throws Exception {
        var view = start("0", out);
        var child = frame(3, "agent.message").put("source", "other");
        child.withObject("/payload").put("text", "private");
        assertNull(view.accept(child, null));
        for (int i = 4; i < 2048; i++) assertNull(view.accept(frame(i, "tool.result"), null));
        var message = frame(2048, "agent.message");
        message.withObject("/payload").put("text", "hello").put("internal", "private")
                .put("isolation", "execution").putArray("generatedFiles")
                .addObject().put("name", "out.txt").put("storageKey", "private");
        assertNull(view.accept(message, null));
        assertTrue(out.toString().contains("event: message.completed"));
        assertFalse(out.toString().contains("private"));
        var run = view.accept(frame(2049, "session.status_idle"), null);
        var result = ExternalAgentApi.terminal("session", RUN, run);
        assertEquals("hello", result.path("text").asText());
        assertEquals("in.txt", result.at("/attachments/0/name").asText());
        assertEquals("out.txt", result.at("/generatedFiles/0/name").asText());
        assertFalse(result.toString().contains("private"));
        assertEquals("2049", view.cursor());
        assertEquals(1, checks.get());
    }

    @Test
    void resumeSkipsDeliveredMessagesButRebuildsTheTerminalAnswer() throws Exception {
        for (var stream : new ByteArrayOutputStream[] {out, null}) {
            var view = start("3", stream);
            var message = frame(3, "agent.message");
            message.withObject("/payload").put("text", "answer");
            view.accept(message, null);
            var result = view.accept(frame(4, "session.status_idle"), null);
            assertEquals("answer", result.at("/result/text").asText());
            assertEquals("4", view.cursor());
        }
        assertEquals(0, out.size());
        assertEquals(2, checks.get());
    }

    @Test
    void rejectsWrongAdmissionDuplicateStartAndAmbiguousTerminalEvidence() throws Exception {
        receipt.put("inputEventId", "wrong");
        assertThrows(Failure.class, () -> start("0", out));
        assertEquals(0, out.size());
        receipt.put("inputEventId", "event-1");
        var view = start("0", out);
        assertThrows(Failure.class, () -> view.accept(frame(3, "session.run_started"), null));
        var ambiguous = start("0", null);
        ambiguous.accept(frame(3, "user.message"), null);
        assertThrows(Failure.class, () -> ambiguous.accept(frame(4, "session.status_idle"), null));
    }

    @Test
    void scriptActionUsesTheValidatedTicketOnly() throws Exception {
        var view = start("0", out);
        var frame = frame(3, "session.requires_action");
        frame.withObject("/payload").put("kind", "tool_confirmation").put("schemaVersion", 1)
                .put("approvalId", UUID.randomUUID().toString()).put("toolName", "studio_python")
                .put("toolUseId", "call").put("inputSha256", "a".repeat(64))
                .put("sessionId", RUNTIME).put("expiresAt", System.currentTimeMillis() + 60000)
                .put("code", "private");
        var action = view.accept(frame, null);
        assertEquals("python", action.at("/scriptApproval/language").asText());
        assertFalse(action.toString().contains("private"));
        assertEquals(1, checks.get());
    }
}
