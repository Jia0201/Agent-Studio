package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class TurnPythonTest {
    static String uuid() { return UUID.randomUUID().toString(); }
    static final String OWNER = uuid() + "/" + uuid() + "/" + uuid();
    static final String SESSION = "sbx_" + uuid().replace("-", "");
    static final String CODE = "  # 脚本样例\nprint(123)\n";

    static RuntimeAgentSpec spec(String agent, String model, List<RuntimeAgentSpec.McpServerSpec> servers) {
        return spec(agent, model, servers, 4);
    }

    static RuntimeAgentSpec spec(String agent, String model, List<RuntimeAgentSpec.McpServerSpec> servers, int budget) {
        return new RuntimeAgentSpec("agent", "tenant", "space", agent, "Test", model,
                "Stay scoped", budget, "", List.of(), servers, Map.of(), null);
    }

    static ObjectNode grant(String id, String mode) {
        return JSON.createObjectNode().put("mode", mode).put("requestKey", "req-1").put("grantId", id);
    }

    static ObjectNode decision(JsonNode ticket, boolean allow) {
        return JSON.createObjectNode().put("tool_use_id", ticket.get("toolUseId").textValue())
                .put("run_id", ticket.get("run_id").textValue())
                .put("approvalId", ticket.get("approvalId").textValue()).put("allow", allow);
    }

    private final SessionNode node = new SessionNode(Map.of(
            "STUDIO_SESSION_SANDBOX_TOKEN", uuid(), "STUDIO_SESSION_SANDBOX_URL", "http://127.0.0.1:1",
            "STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1:1",
            "STUDIO_SKILL_SANDBOX_ENABLED", "true", "STUDIO_SKILL_EXECUTION_TOKEN", uuid()), "127.0.0.1");
    private final RuntimeAgentSpec spec = spec("regular", "model", List.of());
    private final String id = uuid();
    private final TurnFiles files = new TurnFiles(OWNER, SESSION, null);
    private final SessionCall transport = new SessionCall();
    private final InMemoryEventStore events = new InMemoryEventStore();

    @Test void fileHintsAreScopedToAnAuthorizedModelRequestAndDoNotModifyHistory() {
        var grant = grant(id,"auto").put("stepLimit",6).put("workspace",true);
        var context = JSON.createObjectNode().put("runId",id);
        context.putArray("attachments").addObject().put("id",uuid()).put("name","table.csv")
                .put("size",20).put("sha256","e".repeat(64));
        var auth = TurnPython.parse(grant, spec, OWNER, node, context);
        var scoped = new TurnFiles(OWNER, SESSION, context);
        var input = scoped.workerMessage("sum",auth);
        assertEquals("sum", input);
        var messages = List.of(io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage.user(input));
        assertSame(messages, scoped.forModel(messages,List.of(),auth));
        var result = scoped.forModel(messages,List.of(TurnPython.definition()),auth);
        assertTrue(result.get(0).content().contains("table.csv"));
        assertFalse(result.get(0).content().contains("e".repeat(64)));
        assertEquals("sum", messages.get(0).content());
        assertThrows(IllegalArgumentException.class, () -> TurnPython.parse(grant.put("stepLimit",7),spec,OWNER,node,context));
        assertThrows(IllegalArgumentException.class, () -> TurnPython.parse(grant.put("stepLimit",6)
                .put("workspace","yes"),spec,OWNER,node,context));
    }

    @Test void programsAreScopedToTheTurnAndUnknownOrDuplicateLanguagesFailClosed() {
        var context = grant(id, "auto");
        context.putArray("languages").add("shell").add("java");
        var turn = TurnPython.parse(context, spec, OWNER, node, null);
        assertTrue(TurnPython.visible("studio_java",turn));
        assertTrue(TurnPython.visible("studio_shell",turn));
        assertFalse(TurnPython.visible("studio_python",turn));
        assertFalse(TurnPython.visible("studio_node",turn));
        assertFalse(TurnPython.visible("studio_shell",null));
        for (String invalid : List.of("bash", "java")) {
            var bad = context.deepCopy();
            bad.withArray("languages").add(invalid);
            assertThrows(IllegalArgumentException.class, () -> TurnPython.parse(bad, spec, OWNER, node, null));
        }
    }

    @Test void rejectsUnscopedAndMalformedGrantsBeforeAWorkerStarts() {
        var context = grant(id, "auto");
        assertNull(TurnPython.parse(null, spec, OWNER, node, null));
        assertFalse(TurnPython.visible(TurnPython.NAME, null));
        assertTrue(TurnPython.visible("orders", null));
        for (var malformed : List.of(context.deepCopy().put("mode", "always"), context.deepCopy().put("grantId", "x"),
                context.deepCopy().put("requestKey", 1), context.deepCopy().put("requestKey", "a/b"),
                context.deepCopy().put("owner", OWNER), JSON.createObjectNode()))
            assertThrows(IllegalArgumentException.class, () -> TurnPython.parse(malformed, spec, OWNER, node, null));
        var otherRun = JSON.createObjectNode().put("runId", uuid());
        otherRun.putArray("attachments");
        assertThrows(IllegalArgumentException.class, () -> TurnPython.parse(context, spec, OWNER, node, otherRun));
        assertThrows(IllegalArgumentException.class, () -> TurnPython.parse(context, spec, "invalid", node, null));
        var orders = new RuntimeAgentSpec.McpServerSpec("orders", "", List.of("lookup"), Map.of(), "");
        for (var blocked : List.of(spec("studio-builder-" + "a".repeat(64), "model", List.of()),
                spec("orders", "model", List.of(orders))))
            assertThrows(IllegalArgumentException.class, () -> TurnPython.parse(context, blocked, OWNER, node, null));
    }

    @Test void codeIsCheckedBeforeToolUseAndKeptByteExact() throws Exception {
        String boundary = "汉".repeat(5461) + " ";
        assertEquals(boundary, TurnPython.source(JSON.createObjectNode().put("code", boundary)));
        for (String invalid : List.of("", "\n\t\u00a0", "\ufeff", "a\0b", "\ud800", boundary + "!"))
            assertThrows(SecurityException.class, () -> TurnPython.source(JSON.createObjectNode().put("code", invalid)));
        assertThrows(SecurityException.class, () -> TurnPython.source(JSON.createObjectNode().put("code", 12)));
        assertThrows(SecurityException.class, () -> TurnPython.source(JSON.createObjectNode()
                .put("code", CODE).put("location", "other")));
        var call = new ToolCall("a", TurnPython.NAME, JSON.createObjectNode().put("code", CODE).toString());
        TurnPython.validateCalls(List.of(call));
        assertThrows(SecurityException.class, () -> TurnPython.validateCalls(List.of(call, call)));
        assertThrows(SecurityException.class, () -> TurnPython.validateCalls(List.of(
                new ToolCall("unsafe id", TurnPython.NAME, call.argumentsJson()))));
    }

    @Test void aFrozenSkillOrMcpCannotImpersonateThePythonTool() {
        var reserved = StudioMcpToolClient.isolated(List.of(TurnPython.definition()),
                (name, args) -> { throw new AssertionError(); });
        var mcp = new SessionPermissions(null, reserved, java.util.Set.of(), node);
        assertThrows(SecurityException.class, () -> mcp.catalog(spec));
        var script = JSON.createObjectNode().put("memberKey", "main").put("name", TurnPython.NAME)
                .put("description", "frozen").put("resourceVersionId", uuid()).put("packageHash", "a".repeat(64));
        var frozen = new RuntimeAgentSpec("agent", "tenant", "space", "key", "Test", "model",
                "Stay scoped", 4, "", List.of(), List.of(),
                Map.of("studio/skill-scripts.json", JSON.createArrayNode().add(script).toString()), null);
        var ordinary = new SessionPermissions(null, new StudioMcpToolClient("http://127.0.0.1:1"),
                java.util.Set.of(), node);
        assertThrows(SecurityException.class, () -> ordinary.catalog(frozen));
    }

    private int dispatches;

    private String invoke(TurnPython grant, long timeout) throws Exception {
        var args = JSON.createObjectNode().put("code", CODE);
        return grant.invoke(OWNER, SESSION, new ToolCall("call", TurnPython.NAME, args.toString()), args,
                node, events, transport, files, timeout, () -> dispatches++);
    }

    @Test void expiryAndCancellationPreventApprovalAndLateDispatch() {
        var context = grant(id, "auto");
        var turn = TurnPython.parse(context, spec, OWNER, node, null);
        assertThrows(TimeoutException.class, () -> invoke(turn, 25));
        assertEquals(0, dispatches);
        var event = events.list(SESSION, 0, 1).get(0);
        assertEquals("session.requires_action", event.type());
        assertThrows(TurnPython.Stale.class,
                () -> turn.preview(SESSION, id, event.payload().get("approvalId").textValue()));
        assertThrows(TurnPython.Stale.class, () -> turn.decide(SESSION, decision(event.payload(), true), events));
        assertThrows(SecurityException.class, () -> invoke(turn, 25));
        assertFalse(TurnPython.visible(TurnPython.NAME, turn));
        transport.cancel();
        for (String mode : List.of("confirm", "full"))
            assertThrows(InterruptedException.class,
                    () -> invoke(TurnPython.parse(grant(uuid(), mode), spec, OWNER, node, null), 1000));
        assertEquals(1, events.list(SESSION, 0, 20).size());
    }
}
