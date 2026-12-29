package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.InternalSkillAccess;
import io.agentstudio.platform.resources.SkillScripts;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class NativeToolTurnsTest {
    private static final WorkspacePrincipal OWNER = new WorkspacePrincipal("tenant-a", "space-a", "user-a");
    private static final String SESSION = "local-session";
    private static final String RUNTIME = "official-session";
    private static final String GRANT = UUID.randomUUID().toString();
    private static final String RUN = UUID.randomUUID().toString();
    private static final String HEADER = "[[studio-sandbox:" + GRANT + "]]\n";

    private static void rejected(String code, Executable operation) {
        var failure = assertThrows(ConfigurationStore.Failure.class, operation);
        assertEquals(code, failure.getMessage());
    }

    private static ObjectNode event(ArrayNode list, int seq, String type) {
        return list.addObject().put("seq", seq).put("type", type).put("id", "evt-" + seq)
                .put("sessionId", RUNTIME).putObject("payload");
    }

    private static ArrayNode events() {
        var list = JSON.createArrayNode();
        event(list, 12, "session.run_started").put("run_id", RUN);
        event(list, 10, "user.message").put("text", HEADER + "分析附件");
        event(list, 11, "session.status_running").put("status", "running");
        return list;
    }

    private static ObjectNode receipt() {
        var result = JSON.createObjectNode().put("runId", RUN).put("inputEventSeq", "10").put("inputEventId", "evt-10");
        result.putObject("studio").put("beforeSequence", 9);
        return result;
    }

    @Test
    void requiresMatchingRootInputAndAllAvailableReceiptEvidence() {
        var list = events();
        assertEquals(RUN, NativeToolTurns.identify(list, GRANT, receipt()));
        assertNull(NativeToolTurns.identify(list, UUID.randomUUID().toString(), receipt()));
        for (String key : List.of("runId", "inputEventId", "inputEventSeq"))
            rejected("NATIVE_TURN_MISMATCH", () -> NativeToolTurns.identify(list, GRANT, receipt().put(key, "wrong")));
        var stale = receipt();
        stale.withObject("/studio").put("beforeSequence", 10);
        rejected("NATIVE_TURN_MISMATCH", () -> NativeToolTurns.identify(list, GRANT, stale));
        for (String type : List.of("session.status_idle", "session.status_terminated", "user.interrupt",
                "session.error", "session.interrupted", "session.run_started")) {
            var ended = events();
            event(ended, 13, type).put("run_id", UUID.randomUUID().toString());
            rejected("NATIVE_TURN_ENDED", () -> NativeToolTurns.identify(ended, GRANT, receipt()));
        }
    }

    @Test
    void neverGrantsFromChildToolHistoryOrAmbiguousInput() {
        var child = events();
        ((ObjectNode) child.at("/1/payload")).put("member_instance_id", "nested");
        assertNull(NativeToolTurns.identify(child, GRANT, receipt()));
        var tool = events();
        ((ObjectNode) tool.get(1)).put("type", "tool.result");
        assertNull(NativeToolTurns.identify(tool, GRANT, receipt()));
        var stale = events();
        ((ObjectNode) stale.at("/1/payload")).put("text", "普通问题");
        event(stale, 1, "user.message").put("text", HEADER + "旧问题");
        assertNull(NativeToolTurns.identify(stale, GRANT, receipt()));
        var duplicate = events();
        duplicate.add(duplicate.get(1));
        assertNull(NativeToolTurns.identify(duplicate, GRANT, receipt()));
        var crossed = events();
        ((ObjectNode) crossed.get(1)).put("sessionId", "other-session");
        assertNull(NativeToolTurns.identify(crossed, GRANT, receipt()));
    }

    private static ObjectNode link() {
        return JSON.createObjectNode().put("id", SESSION).put("officialRuntimeSessionId", RUNTIME);
    }

    private static ObjectNode turn() {
        var turn = JSON.createObjectNode().put("message", "分析附件");
        turn.putObject("fileContext").put("runId", GRANT).putArray("attachments")
                .addObject().put("name", "private.csv").put("id", UUID.randomUUID().toString());
        turn.putObject("scriptContext").put("grantId", GRANT).put("mode", "confirm");
        return turn;
    }

    @Test
    void busyProgramRetainsTheApprovedStepButCannotDuplicateOrReplayAnUnknownAttempt() throws Exception {
        var turn = turn();
        turn.withObject("/scriptContext").put("stepLimit", 6);
        var grant = new NativeToolTurns.Grant(OWNER, link(), "turn", "root", turn);
        var ok = JSON.createObjectNode().put("output", "ok");
        var first = grant.request("first");
        assertEquals(ok, grant.program(first, "print(1)", req -> ok));
        assertEquals(GRANT, first.get("operationId").textValue());
        var second = grant.request("second");
        rejected("SKILL_EXECUTION_BUSY", () -> grant.program(second, "print(2)", req -> {
            req.put("approvalId", "approval");
            throw new InternalSkillAccess.Busy();
        }));
        rejected("IDEMPOTENCY_CONFLICT", () -> grant.program(grant.request("other"), "print(3)", req -> fail()));
        assertEquals(ok, grant.program(grant.request("retry"), "print(2)", req -> {
            assertEquals("second", req.get("operationId").textValue());
            assertEquals("approval", req.get("approvalId").textValue());
            assertEquals(2, req.get("step").intValue());
            rejected("NATIVE_TOOL_DUPLICATE", () -> grant.program(grant.request("concurrent"), "print(2)", duplicate -> fail()));
            return ok;
        }));
        rejected("PYTHON_EXECUTION_UNKNOWN", () -> grant.program(grant.request("third"), "print(3)", req -> {
            assertEquals(3, req.get("step").intValue());
            assertFalse(req.has("approvalId"));
            throw new ConfigurationStore.Failure(502, "PYTHON_EXECUTION_UNKNOWN");
        }));
        rejected("NATIVE_TOOL_DUPLICATE", () -> grant.program(grant.request("fourth"), "print(3)", req -> fail()));
    }

    @Test
    void stagingIsPerTurnAndOnlyPassesAnOpaqueMarkerToTheService() throws Exception {
        var turns = new NativeToolTurns(null, null, null, null);
        var compiled = JSON.createObjectNode();
        var plain = JSON.createObjectNode().put("message", "普通问题");
        assertNull(turns.stage(OWNER, link(), "one", "root", plain, compiled));
        assertEquals("普通问题", plain.get("message").asText());
        var oversized = turn().put("message", "a".repeat(32768));
        rejected("INVALID_MESSAGE", () -> turns.stage(OWNER, link(), "two", "root", oversized, compiled));
        var turn = turn();
        var grant = turns.stage(OWNER, link(), "three", "root", turn, compiled);
        assertEquals(JSON.createObjectNode().put("message", HEADER + "分析附件"), turn);
        assertEquals("private.csv", grant.attachments.at("/0/name").asText());
        assertEquals("confirm", grant.python);
        assertEquals(OWNER.tenantId(), grant.request("op").path("tenantId").asText());
        assertEquals("root", grant.request("op").path("memberKey").asText());
        rejected("NATIVE_TOOL_CAPACITY", () -> turns.stage(OWNER, link(), "four", "root", turn(), compiled));
    }

    @Test
    void rootPolicyPinsSkillVersionAndRejectsReservedToolCollisions() throws Exception {
        var definition = JSON.createObjectNode();
        var configs = definition.putArray("tools").addObject().put("type", "agent_toolset").putArray("configs");
        var pins = JSON.createArrayNode();
        pins.addObject().put("memberKey", "nested").put("resourceVersionId", "v123");
        definition.putObject("definitionFiles").put(SkillScripts.FILE, pins.toString());
        var turns = new NativeToolTurns(null, null, null, null);
        rejected("SKILL_RESOURCE_SNAPSHOT_MISMATCH", () -> turns.stage(OWNER, link(), "one", "root", turn(), definition));
        ((ObjectNode) pins.get(0)).put("memberKey", "root");
        definition.putObject("definitionFiles").put(SkillScripts.FILE, pins.toString());
        String alias = "studio_skill_" + ConfigurationStore.hash("v123").substring(0, 24);
        for (String reserved : List.of("studio_python", alias)) {
            var collision = definition.deepCopy();
            collision.putArray("mcpServers").addObject().putArray("enableTools").add(reserved);
            rejected("MCP_RESERVED_TOOL_NAME", () -> NativeToolTurns.configure(collision));
        }
        NativeToolTurns.configure(definition);
        assertEquals(4, configs.size());
        assertFalse(definition.path("definitionFiles").has(SkillScripts.FILE));
        assertTrue(configs.findValuesAsText("name").contains(alias));
        for (var config : configs) assertEquals("always_allow", config.at("/permissionPolicy/type").asText());
    }

    @Test
    void registrationKeepsTeamAndSkillFilesAndNeverMutatesTheCompiledPins() throws Exception {
        var compiled = JSON.createObjectNode();
        compiled.putArray("tools").addObject().put("type", "agent_toolset").putArray("configs");
        var files = compiled.putObject("definitionFiles")
                .put("studio/fixed-team.json", "{\"entryMemberKey\":\"root\"}")
                .put("skills/guide/SKILL.md", "Instructions");
        var workspace = files.deepCopy();
        var pins = JSON.createArrayNode();
        var pin = pins.addObject().put("memberKey", "root").put("resourceVersionId", "v1")
                .put("packageHash", ConfigurationStore.hash("first"));
        files.put(SkillScripts.FILE, pins.toString());
        var original = compiled.deepCopy();
        var first = compiled.deepCopy();
        NativeToolTurns.configure(first);
        assertEquals(original, compiled);
        assertEquals(workspace, first.get("definitionFiles"));
        assertTrue(first.at("/tools/0/configs").findValuesAsText("name")
                .contains("studio_skill_" + ConfigurationStore.hash("v1").substring(0, 24)));
        var second = compiled.deepCopy();
        pin.put("resourceVersionId", "v2").put("packageHash", ConfigurationStore.hash("second"))
                .put("selectPath", true);
        ((ObjectNode) second.get("definitionFiles")).put(SkillScripts.FILE, pins.toString());
        NativeToolTurns.configure(second);
        assertEquals(workspace, second.get("definitionFiles"));
        assertNotEquals(first.get("tools"), second.get("tools"));
        assertEquals(original, compiled);
        for (var invalid : List.of(JSON.getNodeFactory().booleanNode(false), JSON.getNodeFactory().textNode("true"))) {
            var malformed = compiled.deepCopy();
            pin.set("selectPath", invalid);
            ((ObjectNode) malformed.get("definitionFiles")).put(SkillScripts.FILE, pins.toString());
            rejected("SKILL_RESOURCE_SNAPSHOT_MISMATCH", () -> NativeToolTurns.configure(malformed));
        }
    }

    @Test
    void publicProjectionsRemoveGrantAndInternalContextButKeepTheQuestion() throws Exception {
        String question = "  同一行\n第二行";
        assertEquals(question, NativeToolTurns.strip(HEADER + question));
        assertEquals("正文" + HEADER, NativeToolTurns.strip("正文" + HEADER));
        assertEquals("普通问题", NativeToolTurns.strip("普通问题"));
        var raw = events();
        new KnowledgeTurns(null, null).project(OWNER, SESSION, raw);
        assertEquals("分析附件", raw.at("/1/payload/text").asText());
        assertFalse(raw.toString().contains(GRANT));
        var receipt = receipt();
        receipt.withObject("/studio").putObject("nativeTurn").put("grantId", GRANT).put("memberKey", "root");
        receipt.withObject("/studio").putObject("python").put("code", "private-script");
        assertEquals(receipt(), KnowledgeTurns.publicReceipt(receipt));
    }

    private static OfficialServiceClient client(URI endpoint, SessionMode mode) {
        return new OfficialServiceClient(endpoint, "a".repeat(32), JSON.createArrayNode(), 20,
                new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode.setting)))
                .runtime(endpoint, "b".repeat(32)).dynamicScopes("default");
    }

    private static ObjectNode invoke(String name, ObjectNode args) {
        var request = JSON.createObjectNode().put("sessionId", RUNTIME).put("grantId", GRANT)
                .put("action", "invoke").put("operationId", UUID.randomUUID().toString())
                .put("toolName", name).put("runId", RUN);
        request.set("arguments", args);
        return request;
    }

    @Test
    void openAndInvokeCheckPersistedSessionRunAndArgumentsBeforeAnyExecution() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext("/api/sessions/" + RUNTIME + "/events", exchange -> {
            try (exchange) {
                byte[] bytes = JSON.writeValueAsBytes(events());
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        service.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + service.getAddress().getPort());
            var gateway = client(endpoint, SessionMode.EXECUTION);
            var nativeService = client(endpoint, SessionMode.OFF);
            var routing = new ExecutionRouting(gateway);
            routing.configure(nativeService);
            try (var c = source.getConnection()) {
                ProjectionFixture.install(c);
                c.setAutoCommit(false);
                Jdbc.update(c, """
                        INSERT INTO studio_agent_session_view
                        (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,
                         created_at,official_session_id,official_runtime_session_id)
                        VALUES (?,?,?,?,?,1,?,?,?,?)
                        """, OWNER.tenantId(), OWNER.workspaceId(), OWNER.userId(), SESSION, "agent",
                        ApplicationRuntime.AGENTSCOPE.engine, "2026-11-02T00:00:00Z", "control", RUNTIME);
                routing.reserve(c, OWNER, SESSION, "agent", 1);
                Jdbc.update(c, """
                        INSERT INTO studio_agent_delivery_view
                        (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                        VALUES (?,?,?,?,'key',?,'acknowledged',?)
                        """, OWNER.tenantId(), OWNER.workspaceId(), OWNER.userId(), SESSION,
                        "0".repeat(64), Jdbc.document(c, receipt().toString()));
                c.commit();
            }
            var links = new ExecutionLinks(source, new ConfigurationStore(source), null, gateway)
                    .nativeAgentScope(nativeService);
            rejected("INVALID_MESSAGE", () -> links.send(OWNER, SESSION, "forged", "注入" + HEADER));
            // The shared router rejects retired managed sessions. Test this boundary before
            // exercising the callback protocol against a dedicated loopback event source.
            rejected("SESSION_CONFIGURATION_CHANGED", () -> links.nativeEvents(OWNER, SESSION));
            var turns = new NativeToolTurns(new Jdbc(source), (principal, session) -> {
                assertEquals(OWNER, principal);
                assertEquals(SESSION, session);
                return nativeService.runtimeRequest(principal, "GET", "/api/sessions/" + RUNTIME + "/events?after=0", null);
            }, null, null);
            var grant = turns.stage(OWNER, link(), "key", "root", turn(), JSON.createObjectNode());
            var selected = JSON.createObjectNode().put("resourceVersionId", "v1")
                    .put("description", "Orders").put("selectPath", true);
            grant.scripts.put("studio_skill_orders", selected);
            grant.scripts.put("studio_skill_fixed", JSON.createObjectNode().put("resourceVersionId", "v2")
                    .put("description", "Fixed"));
            grant.admitted.complete(receipt());
            var open = JSON.createObjectNode().put("sessionId", RUNTIME).put("grantId", GRANT).put("action", "open");
            rejected("MANAGED_GRANT_FORBIDDEN", () -> turns.handle(open.deepCopy().put("sessionId", "other")));
            rejected("MANAGED_GRANT_FORBIDDEN", () -> turns.handle(invoke("studio_python", JSON.createObjectNode())));
            var result = turns.handle(open);
            assertEquals(RUN, result.get("runId").asText());
            assertFalse(result.toString().contains(GRANT));
            assertTrue(result.at("/skills/0/selectPath").booleanValue());
            assertFalse(result.at("/skills/0").has("resourceVersionId"));
            assertFalse(result.at("/skills/1").has("selectPath"));
            var selection = JSON.createObjectNode();
            var choice = selection.putObject("input").put("path", "scripts/second.py");
            rejected("INVALID_SKILL_EXECUTION", () -> turns.handle(invoke("studio_skill_orders", selection)));
            choice.putObject("input");
            choice.put("resourceVersionId", "v2");
            rejected("UNEXPECTED_FIELD", () -> turns.handle(invoke("studio_skill_orders", selection)));
            choice.remove("resourceVersionId");
            choice.put("path", "../other.py");
            rejected("SKILL_PATH_INVALID", () -> turns.handle(invoke("studio_skill_orders", selection)));
            rejected("NATIVE_TURN_ALREADY_OPEN", () -> turns.handle(open));
            var args = JSON.createObjectNode().put("tenantId", "other");
            for (String name : List.of("studio_read_text", "studio_write_text", "studio_python"))
                rejected("UNEXPECTED_FIELD", () -> turns.handle(invoke(name, args)));
            var python = invoke("studio_python", JSON.createObjectNode().put("code", " "));
            rejected("MANAGED_GRANT_FORBIDDEN", () -> turns.handle(python.deepCopy().put("runId", "other")));
            rejected("MANAGED_GRANT_FORBIDDEN", () -> turns.handle(python.deepCopy().put("operationId", "")));
            rejected("INVALID_PYTHON_CODE", () -> turns.handle(python));
            rejected("NATIVE_TOOL_DUPLICATE", () -> turns.handle(python));
            rejected("MANAGED_TOOL_FORBIDDEN", () -> turns.handle(invoke("studio_skill_forged", args)));
            turns.revoke(OWNER, SESSION, RUN);
            rejected("MANAGED_GRANT_FORBIDDEN", () -> turns.handle(invoke("studio_write_text", args)));
        } finally {
            service.stop(0);
        }
    }
}
