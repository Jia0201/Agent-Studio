package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.execution.InternalModelAccess;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** H2 with published workspace versions and a recording sandbox. */
class InternalToolAccessTest {
    private final SkillRuntimeFilesTest runtime = new SkillRuntimeFilesTest();
    private final List<JsonNode> jobs = new ArrayList<>();
    private ObjectNode request;
    private InternalToolAccess access;
    private JsonNode saved;

    @BeforeEach void setup() throws Exception {
        runtime.setup();
        var fixture = runtime.fixture;
        var actor = fixture.actor;
        var resources = new Resources(fixture.db, new byte[32], Set.of(), Set.of(), SessionMode.EXECUTION);
        fixture.resources = resources;
        ToolTestSandbox.install(resources, actor, spec -> {
            jobs.add(spec);
            return "{\"answer\":42}";
        });
    }

    private void bind(ToolWorkspace tools, ObjectNode http) throws Exception {
        var fixture = runtime.fixture;
        var actor = fixture.actor;
        var owner = actor.principal();
        var resources = fixture.resources;
        access = new InternalToolAccess(resources, tools);
        var config = JSON.createObjectNode().put("kind", "python").put("name", "订单")
                .put("functionName", "order_lookup").put("description", "查询订单")
                .put("source", "def main(input):\n    return {'answer': input['order']}");
        if (http != null) {
            config.remove("source");
            config.setAll(http);
        }
        var schema = config.putObject("inputSchema").put("type", "object").put("additionalProperties", false);
        schema.putObject("properties").putObject("order").put("type", "integer");
        schema.putArray("required").add("order");
        var draft = tools.save(actor, null, null, config, "new-tool");
        var published = tools.publish(actor, draft.get("id").asText(),
                JSON.createObjectNode().put("expectedRevision", draft.get("revision").asText()), "release-tool");
        var version = published.get("publishedVersionId").asText();
        var release = fixture.db.read(c -> one(c, """
                SELECT resource_id,revision FROM studio_res_version_view WHERE id=?
                """, version));
        var definition = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.at("/members/0");
        member.put("systemPrompt", "Use the published order tool to check orders.");
        member.putObject("model").put("id", "controlled").put("revision", "1");
        member.putArray("customToolBindings").addObject().put("id", text(release, "resource_id"))
                .put("revision", text(release, "revision"));
        var store = new ConfigurationStore(fixture.db.source);
        store.freezeWith(new ExecutionResources(resources)::freezeDefinition);
        saved = store.save(owner, null, null, "bind", definition);
        String session = "exec_" + "d".repeat(32);
        fixture.db.tx(c -> update(c, """
                INSERT INTO studio_agent_session_view
                    (tenant_id,workspace_id,user_id,session_id,official_session_id,official_runtime_session_id,
                     agent_id,configuration_revision,engine,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), id(), session, session,
                saved.path("id").asText(), 1L, "pi-agent-java-0.1.0", Instant.now().toString()));
        request = JSON.createObjectNode().put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                .put("userId", owner.userId()).put("officialRuntimeSessionId", session).put("memberKey", "main")
                .put("resourceVersionId", version).put("name", "order_lookup").put("runId", id()).put("operationId", id());
        request.putObject("input").put("order", 42);
    }

    @AfterEach void close() throws Exception { runtime.closeDatabase(); }

    @Test void olderToolVersionsPinnedByAnAgentOrSessionPreventDeletion() throws Exception {
        var fixture = runtime.fixture;
        var actor = fixture.actor;
        var tools = new ToolWorkspace(fixture.resources);
        bind(tools, null);
        var id = tools.list(actor, Map.of()).at("/items/0/id").asText();
        String version = request.get("resourceVersionId").asText();
        var config = tools.detail(actor, id).get("configuration");
        tools.save(actor, id, 2L, config, "edit");
        tools.publish(actor, id, JSON.createObjectNode().put("expectedRevision", "3"), "republish");
        Failure pinned = assertThrows(Failure.class, () -> tools.delete(actor, id, 4L, "delete"));
        assertEquals("TOOL_IN_USE", pinned.getMessage());
        assertEquals(409, pinned.status);
        var unbound = saved.get("definition").deepCopy();
        ((ObjectNode) unbound.at("/members/0")).remove("customToolBindings");
        var store = new ConfigurationStore(fixture.db.source);
        store.save(actor.principal(), saved.get("id").asText(), 1L, "unbind", unbound);
        assertEquals("TOOL_IN_USE", assertThrows(Failure.class,
                () -> tools.delete(actor, id, 4L, "delete")).getMessage());
        assertEquals(config, tools.version(actor, id, version).get("configuration"));
    }

    @Test void onlyConfirmedNonExecutionCanReopenTheExactPublishedToolRequest() throws Exception {
        var fixture = runtime.fixture;
        bind(new ToolWorkspace(fixture.resources), null);
        ToolTestSandbox.install(fixture.resources, fixture.actor, spec -> {
            jobs.add(spec);
            if (jobs.size() == 1) throw new SkillExecution.AtCapacity();
            if (jobs.size() == 3) throw new java.io.IOException();
            return "{\"answer\":42}";
        });
        var busy = assertThrows(Failure.class, () -> access.execute(request));
        assertEquals(503, busy.status);
        assertEquals("TOOL_SANDBOX_BUSY", busy.getMessage());
        var changed = request.deepCopy();
        changed.withObject("/input").put("order", 7);
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class, () -> access.execute(changed)).getMessage());
        assertEquals(1, jobs.size());
        assertEquals(access.execute(request), access.execute(request));
        assertEquals(2, jobs.size());
        request.put("operationId", id());
        assertEquals("TOOL_RESULT_UNKNOWN", assertThrows(Failure.class, () -> access.execute(request)).getMessage());
        assertEquals("TOOL_EXECUTION_UNKNOWN", assertThrows(Failure.class, () -> access.execute(request)).getMessage());
        assertEquals(3, jobs.size());
    }

    @Test void onlyTheGatewayCredentialCanSubmitAPublishedCall() throws Exception {
        bind(new ToolWorkspace(runtime.fixture.resources), null);
        String token = id();
        var client = HttpClient.newHttpClient();
        try (var server = new PlatformServer(0, new ConfigurationStore(runtime.fixture.db.source), Map.of())) {
            server.modelCredentials(new InternalModelAccess(runtime.fixture.resources, token));
            server.start();
            var url = URI.create("http://127.0.0.1:" + server.port() + InternalToolAccess.PATH);
            var post = HttpRequest.newBuilder(url).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(request.toString()));
            var handler = HttpResponse.BodyHandlers.ofString();
            assertEquals(401, client.send(post.build(), handler).statusCode());
            assertEquals(401, client.send(post.setHeader("Authorization", "Bearer " + id()).build(), handler).statusCode());
            assertTrue(jobs.isEmpty());
            var result = client.send(post.setHeader("Authorization", "Bearer " + token).build(), handler);
            assertEquals(200, result.statusCode(), result.body());
            assertEquals(access.execute(request), JSON.readTree(result.body()));
            assertEquals(1, jobs.size());
        }
    }

    @Test void compilesOnlyMetadataAndChecksEverySubmissionIncludingReplay() throws Exception {
        bind(new ToolWorkspace(runtime.fixture.resources), null);
        var owner = runtime.fixture.actor.principal();
        var compiler = runtime.compiler();
        var compiled = compiler.compile(owner, saved);
        assertEquals(compiled, compiler.compile(owner, saved));
        assertEquals(request.get("resourceVersionId"), compiled.at("/customTools/0/resourceVersionId"));
        assertEquals(5, compiled.at("/customTools/0").size());
        assertFalse(compiled.toString().contains("def main"));
        assertTrue(compiled.get("mcpServers").isEmpty());
        assertThrows(Failure.class, () -> compiler.compile(owner, saved, SessionMode.OFF));
        var output = access.execute(request);
        assertEquals(42, JSON.readTree(output.get("output").asText()).get("answer").asInt());
        assertEquals(output, access.execute(request));
        for (var field : List.of("userId", "tenantId", "workspaceId", "resourceVersionId"))
            assertThrows(Failure.class, () -> access.execute(request.deepCopy().put(field, id())));
        for (var bad : List.of(request.deepCopy().put("memberKey", "other"), request.deepCopy().put("name", "other"),
                request.deepCopy().put("officialRuntimeSessionId", "exec_" + "a".repeat(32))))
            assertEquals(403, assertThrows(Failure.class, () -> access.execute(bad)).status);
        var replay = request.deepCopy();
        replay.putObject("input").put("order", 11);
        assertEquals(409, assertThrows(Failure.class, () -> access.execute(replay)).status);
        var invalid = request.deepCopy().put("operationId", id());
        invalid.putObject("input").put("order", "not an integer");
        assertEquals(400, assertThrows(Failure.class, () -> access.execute(invalid)).status);
        assertEquals(1, jobs.size());
        assertEquals(request.get("operationId"), jobs.get(0).get("operationId"));
        assertEquals(request.get("resourceVersionId"), jobs.get(0).get("resourceVersionId"));
    }

    @Test void multipartSendsOnlyNamedTurnFilesAndNeverReplaysTheUpload(@TempDir Path tmp) throws Exception {
        var owner = runtime.fixture.actor.principal();
        var received = new CopyOnWriteArrayList<String>();
        var endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint.createContext("/orders", exchange -> {
            try (exchange) {
                received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(204, -1);
            }
        });
        endpoint.start();
        try {
            var http = JSON.createObjectNode().put("kind", "http").put("method", "POST")
                    .put("url", "http://127.0.0.1:" + endpoint.getAddress().getPort() + "/orders/{receipt}")
                    .put("contentType", "multipart/form-data").put("fileField", "documents");
            var policy = JSON.createObjectNode();
            policy.putArray("connections").add(http.deepCopy().put("tenantId", owner.tenantId())
                    .put("workspaceId", owner.workspaceId()).put("userId", owner.userId()).put("address", "127.0.0.1"));
            var file = Files.createFile(tmp.resolve("connections.json"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, policy.toString());
            var tools = new ToolWorkspace(runtime.fixture.resources, file.toString());
            bind(tools, http);
            var compiled = runtime.compiler().compile(owner, saved);
            var schema = compiled.at("/customTools/0/parametersSchema");
            assertEquals("array", schema.at("/properties/documents/type").textValue());
            assertEquals("receipt", schema.at("/required/1").textValue());
            assertEquals("documents", schema.at("/required/2").textValue());
            assertFalse(compiled.toString().contains(http.get("url").textValue()));
            var files = new SessionFiles(runtime.fixture.resources, runtime.storage, true);
            var parts = JSON.createArrayNode();
            parts.addObject().put("name", "first.txt").put("contentBase64", "Zmlyc3Q=");
            parts.addObject().put("name", "second.txt").put("contentBase64", "c2Vjb25k");
            files.begin(owner, request.path("officialRuntimeSessionId").asText(), request.path("runId").asText(),
                    SessionFiles.validate(parts));
            request.withObject("/input").put("receipt", "A1001").putArray("documents").add("second.txt");
            var result = access.execute(request, files);
            assertEquals(204, JSON.readTree(result.get("output").asText()).path("status").intValue());
            assertEquals(result, access.execute(request, files));
            var sent = received.get(0);
            assertFalse(sent.contains("A1001"));
            assertTrue(sent.contains("name=\"documents\"; filename=\"second.txt\""));
            assertTrue(sent.contains("\r\nsecond\r\n"));
            assertFalse(sent.contains("first"));
            for (var value : List.of("missing.txt", "../first.txt", "https://example.org/a")) {
                var bad = request.deepCopy().put("operationId", id());
                bad.withObject("/input").putArray("documents").add(value);
                assertThrows(Failure.class, () -> access.execute(bad, files));
            }
            var foreign = request.deepCopy().put("operationId", id()).put("runId", id());
            assertThrows(Failure.class, () -> access.execute(foreign, files));
            assertEquals(1, received.size());
        } finally {
            endpoint.stop(0);
        }
    }
}
