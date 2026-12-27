package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Platform lifecycle tests against H2 and an explicitly controlled gateway port (no upstream
 * calls).
 */
public class McpWorkspaceTest {
    public Jdbc db;
    public Resources resources;
    public Accounts.Actor owner;
    McpWorkspace workspaces;
    ControlledGateway gateway;
    static final String HASH = "a".repeat(64);

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    c.createStatement().execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
                    return null;
                });
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000921", "Controlled-mcp-workspace-only", "MCP test");
        owner =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "MCP test",
                        "19900000921",
                        "Test");
        resources = new Resources(db, new byte[32], Set.of());
        gateway = new ControlledGateway();
        workspaces = new McpWorkspace(resources, gateway);
    }

    class ControlledGateway implements McpWorkspace.Gateway {
        AtomicInteger calls = new AtomicInteger(),
                effects = new AtomicInteger(),
                discovers = new AtomicInteger(),
                prepares = new AtomicInteger();
        boolean unknown, toolError, rejectPublish;
        String rejection;
        JsonNode arguments;
        Map<String, JsonNode> audit = new HashMap<>();

        public JsonNode discover(Accounts.Actor a, JsonNode r) {
            discovers.incrementAndGet();
            return node(
                    Map.of(
                            "catalogHash",
                            HASH,
                            "tools",
                            List.of(
                                    Map.of(
                                            "name",
                                            "lookup",
                                            "inputSchema",
                                            Map.of("type", "object"),
                                            "outputSchema",
                                            Map.of(
                                                    "type",
                                                    "object",
                                                    "properties",
                                                    Map.of(
                                                            "upstream",
                                                            Map.of("type", "string")))))));
        }

        public JsonNode prepare(Accounts.Actor a, JsonNode r, String h) {
            prepares.incrementAndGet();
            if (rejectPublish) throw fail(403, "HTTP_TOOL_APPROVAL_REQUIRED");
            return node(
                    Map.of(
                            "catalogHash",
                            HASH,
                            "policyApproved",
                            true,
                            "tools",
                            List.of("lookup")));
        }

        public JsonNode call(
                Accounts.Actor a,
                JsonNode r,
                String h,
                String operation,
                String tool,
                JsonNode input) {
            calls.incrementAndGet();
            if (rejection != null) throw fail(403, rejection);
            effects.incrementAndGet();
            arguments = input.deepCopy();
            var receipt =
                    node(
                            Map.of(
                                    "operationId",
                                    operation,
                                    "state",
                                    "completed",
                                    "arguments",
                                    input,
                                    "result",
                                    Map.of(
                                            "isError",
                                            toolError,
                                            "structuredContent",
                                            Map.of(
                                                    "count",
                                                    0,
                                                    "enabled",
                                                    false,
                                                    "empty",
                                                    List.of(),
                                                    "nested",
                                                    Map.of("apiKey", "PRIVATE_ECHO", "value", 0)),
                                            "content",
                                            List.of(
                                                    Map.of(
                                                            "type",
                                                            "text",
                                                            "text",
                                                            "{\"password\":\"PRIVATE_TEXT\",\"count\":0}")))));
            audit.put(operation, receipt);
            if (unknown) throw fail(409, "TOOL_RESULT_UNKNOWN");
            return receipt;
        }

        public JsonNode audit(
                Accounts.Actor a, JsonNode r, String operation, String cursor, int limit) {
            if (unknown) throw fail(404, "OPERATION_NOT_FOUND");
            return audit.getOrDefault(operation, node(Map.of("state", "unknown")));
        }
    }

    ObjectNode config(String source) {
        var c = McpWorkspace.object().put("name", "Controlled MCP").put("sourceType", source);
        if (source.equals("remote_mcp"))
            c.set(
                    "connection",
                    node(
                            Map.of(
                                    "url",
                                    "https://tools.example/mcp",
                                    "transport",
                                    "streamable-http")));
        var tool = c.putArray("tools").addObject().put("name", "lookup").put("enabled", true);
        if (source.equals("http")) {
            tool.set(
                    "request",
                    node(
                            Map.of(
                                    "method",
                                    "GET",
                                    "url",
                                    "https://tools.example/orders",
                                    "timeoutMs",
                                    1000)));
            tool.set("inputSchema", node(Map.of("type", "object")));
            tool.set(
                    "response",
                    node(
                            Map.of(
                                    "success",
                                    Map.of(
                                            "statusCodes",
                                            List.of(200),
                                            "assertions",
                                            List.of(
                                                    Map.of(
                                                            "from",
                                                            "/count",
                                                            "operator",
                                                            "exists"))))));
        }
        return c;
    }

    String create(String source) throws Exception {
        return workspaces
                .save(owner, null, null, config(source), "create")
                .at("/workspace/id")
                .asText();
    }

    String revision(String id) throws Exception {
        return workspaces.detail(owner, id).at("/draft/revision").asText();
    }

    JsonNode expected(String id) throws Exception {
        return node(Map.of("expectedRevision", revision(id)));
    }

    void discover(String id) throws Exception {
        workspaces.discover(owner, id, expected(id), "discover-" + revision(id));
    }

    JsonNode request(String id) throws Exception {
        return node(
                Map.of(
                        "expectedRevision",
                        revision(id),
                        "tool",
                        "lookup",
                        "arguments",
                        Map.of("count", 0, "enabled", false)));
    }

    JsonNode source(String id, String operation) throws Exception {
        return node(Map.of("expectedRevision", revision(id), "operationId", operation));
    }

    @Test
    void draftsArePrivateVersionedIdempotentAndFilterable() throws Exception {
        String id = create("http");
        assertEquals("1", revision(id));
        assertEquals(
                id,
                workspaces
                        .save(owner, null, null, config("http"), "create")
                        .at("/workspace/id")
                        .asText());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        workspaces.save(
                                                owner, null, null, config("remote_mcp"), "create"))
                        .status);
        workspaces.save(owner, id, 1L, config("http").put("name", "Changed"), "edit");
        assertEquals("2", revision(id));
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.save(owner, id, 1L, config("http"), "stale"))
                        .status);
        assertEquals(
                1, workspaces.list(owner, "Changed", "http", "draft", 1, 12).path("total").asInt());
        assertEquals(0, workspaces.list(owner, "", "remote_mcp", "", 1, 12).path("total").asInt());
        for (var other :
                List.of(
                        new Accounts.Actor(
                                "other",
                                owner.spaceId(),
                                owner.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                owner.userId(),
                                "other",
                                owner.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                owner.userId(),
                                owner.spaceId(),
                                "other",
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                "")))
            assertThrows(ConfigurationStore.Failure.class, () -> workspaces.detail(other, id));
    }

    @Test
    void discoveryDoesNotCallToolAndConfigurationChangesInvalidateEvidence() throws Exception {
        String id = create("http");
        discover(id);
        var first = workspaces.detail(owner, id);
        assertEquals("configuration_validated", first.at("/workspace/connection/status").asText());
        assertEquals(0, gateway.calls.get());
        assertEquals(1, gateway.discovers.get());
        workspaces.discover(owner, id, node(Map.of("expectedRevision", "1")), "discover-1");
        assertEquals(1, gateway.discovers.get());
        var next = config("http");
        ((ObjectNode) next.at("/tools/0/request")).put("timeoutMs", 500);
        workspaces.save(owner, id, 2L, next, "edit");
        assertTrue(workspaces.detail(owner, id).at("/workspace/connection/outdated").asBoolean());
        assertEquals(
                "MCP_DISCOVERY_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.publish(owner, id, expected(id), "premature"))
                        .getMessage());
    }

    @Test
    void publicationRequiresOperatorApprovalAndHistoricalVersionsStayFrozen() throws Exception {
        String id = create("http");
        discover(id);
        gateway.rejectPublish = true;
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> workspaces.publish(owner, id, expected(id), "denied"));
        assertTrue(workspaces.versions(owner, id).path("items").isEmpty());
        assertTrue(resources.list(owner, "agent-resource").isEmpty());
        gateway.rejectPublish = false;
        var first = workspaces.publish(owner, id, expected(id), "publish");
        String resource = first.at("/publication/resourceId").asText();
        assertEquals("1", first.at("/publication/version").asText());
        var snapshot = workspaces.version(owner, id, "1");
        assertTrue(snapshot.path("readOnly").asBoolean());
        assertEquals(0, gateway.calls.get());
        var next = config("http").put("name", "Second configuration");
        workspaces.save(owner, id, 3L, next, "edit");
        assertEquals("modified", workspaces.detail(owner, id).at("/workspace/status").asText());
        assertEquals(snapshot, workspaces.version(owner, id, "1"));
        discover(id);
        var second = workspaces.publish(owner, id, expected(id), "publish-two");
        assertEquals(resource, second.at("/publication/resourceId").asText());
        assertEquals("2", second.at("/publication/resourceRevision").asText());
        assertEquals(2, workspaces.versions(owner, id).path("items").size());
        assertEquals(snapshot, workspaces.version(owner, id, "1"));
        var fixed =
                resources.db.read(
                        c -> resources.get(c, owner, "agent-resource", resource, 1L, false));
        assertEquals("Controlled MCP", fixed.path("name").asText());
        assertEquals(HASH, fixed.at("/manifest/sourceCatalogHash").asText());
    }

    @Test
    void testCallPreservesZeroFalseAndRejectsDifferentBodyUnderSameKey() throws Exception {
        String id = create("http");
        discover(id);
        var input = request(id);
        var sent = workspaces.test(owner, id, input, "call");
        assertEquals("completed", sent.path("state").asText());
        assertEquals(0, gateway.arguments.path("count").asInt(-1));
        assertFalse(gateway.arguments.path("enabled").asBoolean(true));
        assertFalse(sent.toString().contains("PRIVATE"));
        assertEquals(sent, workspaces.test(owner, id, input, "call"));
        assertEquals(1, gateway.calls.get());
        var changed = (ObjectNode) input.deepCopy();
        changed.set("arguments", node(Map.of("count", 1)));
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.test(owner, id, changed, "call"))
                        .status);
        assertEquals(sent, workspaces.operationByKey(owner, id, "call"));
        assertEquals(1, workspaces.operations(owner, id, "0", 20).path("items").size());
        workspaces.save(owner, id, 2L, config("http").put("name", "Edited"), "edit");
        assertTrue(workspaces.operationByKey(owner, id, "call").path("outdated").asBoolean());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.test(owner, id, request(id), "call"))
                        .status);
        assertEquals(1, gateway.effects.get());
    }

    @Test
    void unknownOperationCanBeRecoveredByOriginalRequestKeyWithoutRepeatingCall() throws Exception {
        String id = create("http");
        discover(id);
        gateway.unknown = true;
        var input = request(id);
        var sent = workspaces.test(owner, id, input, "lost-response");
        assertEquals("unknown", sent.path("state").asText());
        assertEquals(sent, workspaces.test(owner, id, input, "lost-response"));
        assertEquals(1, gateway.effects.get());
        assertEquals(
                "unknown",
                workspaces.operationByKey(owner, id, "lost-response").path("state").asText());
        gateway.unknown = false;
        var recovered = workspaces.operationByKey(owner, id, "lost-response");
        assertEquals("completed", recovered.path("state").asText());
        assertEquals(sent.path("operationId"), recovered.path("operationId"));
        assertEquals(1, gateway.calls.get());
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> workspaces.operationByKey(owner, id, "never-submitted"));
    }

    @Test
    void rateLimitIsANonDispatchedReceipt() throws Exception {
        String id = create("http");
        discover(id);
        gateway.rejection = "MCP_RATE_LIMITED";
        var rejected = workspaces.test(owner, id, request(id), "limited");
        assertEquals("failed", rejected.path("state").asText());
        assertEquals("not_dispatched", rejected.path("dispatchStatus").asText());
        assertEquals("MCP_RATE_LIMITED", rejected.path("errorCode").asText());
        assertEquals(0, gateway.effects.get());
        assertEquals(rejected, workspaces.test(owner, id, request(id), "limited"));
        assertEquals(1, gateway.calls.get());
    }

    @Test
    void explicitPreflightDenialIsFailedNotUnknownAndCannotBecomeAnExample() throws Exception {
        String id = create("http");
        discover(id);
        gateway.rejection = "HTTP_TOOL_APPROVAL_REQUIRED";
        var sent = workspaces.test(owner, id, request(id), "denied");
        assertEquals("failed", sent.path("state").asText());
        assertEquals("not_dispatched", sent.path("dispatchStatus").asText());
        assertEquals("HTTP_TOOL_APPROVAL_REQUIRED", sent.path("errorCode").asText());
        assertFalse(sent.has("result"));
        assertEquals(0, gateway.effects.get());
        assertEquals(1, gateway.calls.get());
        gateway.rejection = null;
        assertEquals(sent, workspaces.test(owner, id, request(id), "denied"));
        assertEquals(1, gateway.calls.get());
        assertEquals(
                "MCP_SUCCESSFUL_RESULT_REQUIRED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        workspaces.example(
                                                owner,
                                                id,
                                                source(id, sent.path("operationId").asText()),
                                                "bad-example"))
                        .getMessage());
    }

    @Test
    void outputCandidatesUseActualSuccessAreRedactedAndRequireExplicitApplication()
            throws Exception {
        String id = create("http");
        discover(id);
        var sent = workspaces.test(owner, id, request(id), "call");
        var input = source(id, sent.path("operationId").asText());
        var example = workspaces.example(owner, id, input, "example");
        assertEquals(0, example.at("/data/count").asInt(-1));
        assertFalse(example.at("/data/enabled").asBoolean(true));
        assertFalse(example.toString().contains("PRIVATE"));
        var candidate = workspaces.candidate(owner, id, input, "candidate");
        assertEquals("definition", candidate.path("applyMode").asText());
        assertEquals("integer", candidate.at("/schema/properties/count/type").asText());
        assertEquals("boolean", candidate.at("/schema/properties/enabled/type").asText());
        assertEquals("array", candidate.at("/schema/properties/empty/type").asText());
        assertFalse(candidate.at("/schema/properties/empty").has("items"));
        assertFalse(candidate.path("schema").has("required"));
        assertFalse(
                workspaces
                        .detail(owner, id)
                        .at("/draft/configuration/tools/0")
                        .has("outputSchema"));
        workspaces.apply(
                owner,
                id,
                node(
                        Map.of(
                                "expectedRevision",
                                revision(id),
                                "candidateId",
                                candidate.path("id").asText(),
                                "schema",
                                candidate.path("schema"))),
                "apply");
        assertEquals(
                candidate.path("schema"),
                workspaces.detail(owner, id).at("/draft/configuration/tools/0/outputSchema"));
        assertTrue(workspaces.detail(owner, id).at("/workspace/connection/outdated").asBoolean());
        assertEquals(example, workspaces.example(owner, id, input, "example"));
        assertEquals(
                McpWorkspace.object(), McpWorkspace.infer(ConfigurationStore.JSON.nullNode(), 0));
    }

    @Test
    void remoteApplicationStoresSupplementWithoutMutatingUpstreamSchema() throws Exception {
        String id = create("remote_mcp");
        discover(id);
        var catalog = workspaces.detail(owner, id).path("catalog").deepCopy();
        var sent = workspaces.test(owner, id, request(id), "call");
        var candidate =
                workspaces.candidate(
                        owner, id, source(id, sent.path("operationId").asText()), "candidate");
        assertTrue(candidate.path("applicable").asBoolean());
        assertEquals("supplement", candidate.path("applyMode").asText());
        var applied =
                workspaces.apply(
                        owner,
                        id,
                        node(
                                Map.of(
                                        "expectedRevision",
                                        revision(id),
                                        "candidateId",
                                        candidate.path("id").asText(),
                                        "schema",
                                        candidate.path("schema"))),
                        "apply");
        assertEquals(catalog, applied.path("catalog"));
        assertEquals(candidate.path("schema"), applied.at("/platformOutputSchemas/lookup"));
        assertFalse(applied.at("/workspace/connection/outdated").asBoolean());
    }

    @Test
    void toolErrorAndForgedCallerDataCannotBecomeSuccessfulExamples() throws Exception {
        String id = create("http");
        discover(id);
        gateway.toolError = true;
        var sent = workspaces.test(owner, id, request(id), "error");
        assertEquals("completed", sent.path("state").asText());
        assertTrue(sent.at("/result/isError").asBoolean());
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        workspaces.candidate(
                                owner, id, source(id, sent.path("operationId").asText()), "bad"));
        var forged = (ObjectNode) source(id, sent.path("operationId").asText());
        forged.set("data", node(Map.of("fake", true)));
        assertEquals(
                400,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.example(owner, id, forged, "fake"))
                        .status);
        var bad = config("http");
        ((ObjectNode) bad.at("/tools/0"))
                .set("outputSchema", node(Map.of("$ref", "https://private.example/schema")));
        assertEquals(
                "MCP_SCHEMA_REFERENCE_UNSUPPORTED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.save(owner, null, null, bad, "schema"))
                        .getMessage());
    }

    @Test
    void exportRemovesPrivateCredentialIdentityAndMakesRebindingExplicit() throws Exception {
        String credential =
                new McpWorkspaceCredentialApi(resources)
                        .save(owner, null, null, "export-test",
                                node(Map.of("name", "Controlled", "secret", "PRIVATE_FIXTURE")))
                        .path("id").asText();
        var config = config("http");
        config.set(
                "authentication",
                node(
                        Map.of(
                                "type",
                                "bearer",
                                "credentialRef",
                                Map.of("id", credential, "revision", "1"))));
        String id =
                workspaces.save(owner, null, null, config, "create").at("/workspace/id").asText();
        var exported = workspaces.export(owner, id);
        assertEquals("mcp-workspace-template/1", exported.path("formatVersion").asText());
        assertEquals("/authentication", exported.at("/requiredCredentialBindings/0/path").asText());
        assertFalse(exported.toString().contains(credential));
        assertFalse(exported.toString().contains("PRIVATE"));
        assertFalse(exported.path("mcpConfigurationTemplate").has("authentication"));
        assertFalse(exported.has("id"));
    }

    @Test
    void rootJsonPointersAreValidButMissingOrMalformedPointersAreRejected() throws Exception {
        var configuration = config("http");
        var tool = (ObjectNode) configuration.at("/tools/0");
        ((ObjectNode) tool.path("request")).put("method", "POST");
        tool.set("mappings", node(List.of(Map.of("from", "", "in", "body", "target", ""))));
        tool.set(
                "response",
                node(
                        Map.of(
                                "fields",
                                List.of(Map.of("name", "data", "from", "")),
                                "success",
                                Map.of(
                                        "statusCodes",
                                        List.of(200),
                                        "assertions",
                                        List.of(Map.of("from", "", "operator", "exists"))))));
        var saved = workspaces.save(owner, null, null, configuration, "root-pointer");
        assertEquals("", saved.at("/draft/configuration/tools/0/mappings/0/from").asText());
        assertEquals("", saved.at("/draft/configuration/tools/0/mappings/0/target").asText());
        var malformed = (ObjectNode) configuration.deepCopy();
        ((ObjectNode) malformed.at("/tools/0/mappings/0")).put("from", "/bad~escape");
        assertEquals(
                "INVALID_MCP_JSON_POINTER",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        workspaces.save(
                                                owner, null, null, malformed, "invalid-pointer"))
                        .getMessage());
        ((ObjectNode) malformed.at("/tools/0/mappings/0")).remove("from");
        assertEquals(
                "INVALID_MCP_JSON_POINTER",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        workspaces.save(
                                                owner, null, null, malformed, "missing-pointer"))
                        .getMessage());
    }

    @Test
    void httpRoutesReturnDetailAndDirectRequestKeyReceiptWithStrictRevisionHeaders()
            throws Exception {
        var boundary = new McpWorkspaceApi(workspaces);
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                x -> {
                    try {
                        var result = boundary.handle(x, owner);
                        byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(result.body());
                        x.sendResponseHeaders(result.status(), bytes.length);
                        x.getResponseBody().write(bytes);
                    } catch (ConfigurationStore.Failure failure) {
                        byte[] bytes =
                                ConfigurationStore.JSON.writeValueAsBytes(
                                        Map.of("error", failure.getMessage()));
                        x.sendResponseHeaders(failure.status, bytes.length);
                        x.getResponseBody().write(bytes);
                    } catch (Exception failure) {
                        x.sendResponseHeaders(500, -1);
                    } finally {
                        x.close();
                    }
                });
        server.start();
        try {
            var client = java.net.http.HttpClient.newHttpClient();
            String base =
                    "http://127.0.0.1:"
                            + server.getAddress().getPort()
                            + "/api/studio/mcp-workspaces";
            var create =
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(base))
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", "http-create")
                            .POST(
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            json(config("http"))))
                            .build();
            var created = client.send(create, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(201, created.statusCode(), created.body());
            String id =
                    ConfigurationStore.JSON.readTree(created.body()).at("/workspace/id").asText();
            assertDoesNotThrow(() -> UUID.fromString(id));
            var patch =
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + "/" + id))
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", "http-edit")
                            .method(
                                    "PATCH",
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            json(config("http"))));
            assertEquals(
                    428,
                    client.send(patch.build(), java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    400,
                    client.send(
                                    patch.header("If-Match", "not-a-revision").build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            var filtered =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base
                                                            + "?sourceType=http&status=draft&page=1&pageSize=12"))
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, filtered.statusCode(), filtered.body());
            assertEquals(
                    1, ConfigurationStore.JSON.readTree(filtered.body()).path("total").asInt());
            discover(id);
            gateway.unknown = true;
            var call =
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create(base + "/" + id + "/test-calls"))
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", "http-lost")
                            .POST(
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            json(request(id))))
                            .build();
            var unknown = client.send(call, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(409, unknown.statusCode(), unknown.body());
            String operation =
                    ConfigurationStore.JSON.readTree(unknown.body()).path("operationId").asText();
            var lookup =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base
                                                            + "/"
                                                            + id
                                                            + "/test-calls?requestKey=http-lost"))
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, lookup.statusCode(), lookup.body());
            var receipt = ConfigurationStore.JSON.readTree(lookup.body());
            assertEquals(operation, receipt.path("operationId").asText());
            assertFalse(receipt.has("items"));
            assertEquals(1, gateway.calls.get());
            assertEquals(
                    404,
                    client.send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    java.net.URI.create(
                                                            base
                                                                    + "/"
                                                                    + id
                                                                    + "/test-calls?requestKey=never-dispatched"))
                                            .GET()
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void listReadsPageAndTotalInOneQueryWithoutGatewayCalls() throws Exception {
        for (int i = 0; i < 13; i++)
            workspaces.save(
                    owner,
                    null,
                    null,
                    config("http").put("name", "metadata_" + i),
                    "metadata-" + i);
        var queries = new AtomicInteger();
        var source =
                (javax.sql.DataSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {javax.sql.DataSource.class},
                                (proxy, method, args) -> {
                                    try {
                                        Object result = method.invoke(db.source, args);
                                        if (!(result instanceof java.sql.Connection connection))
                                            return result;
                                        return java.lang.reflect.Proxy.newProxyInstance(
                                                getClass().getClassLoader(),
                                                new Class<?>[] {java.sql.Connection.class},
                                                (cp, cm, ca) -> {
                                                    try {
                                                        Object value = cm.invoke(connection, ca);
                                                        if (!(value
                                                                instanceof
                                                                java.sql.Statement statement))
                                                            return value;
                                                        Class<?> type =
                                                                value
                                                                                instanceof
                                                                                java.sql
                                                                                        .PreparedStatement
                                                                        ? java.sql.PreparedStatement
                                                                                .class
                                                                        : java.sql.Statement.class;
                                                        return java.lang.reflect.Proxy
                                                                .newProxyInstance(
                                                                        getClass().getClassLoader(),
                                                                        new Class<?>[] {type},
                                                                        (sp, sm, sa) -> {
                                                                            if (sm.getName()
                                                                                    .startsWith(
                                                                                            "execute"))
                                                                                queries
                                                                                        .incrementAndGet();
                                                                            try {
                                                                                return sm.invoke(
                                                                                        statement,
                                                                                        sa);
                                                                            } catch (
                                                                                    java.lang
                                                                                                    .reflect
                                                                                                    .InvocationTargetException
                                                                                            failure) {
                                                                                throw failure
                                                                                        .getCause();
                                                                            }
                                                                        });
                                                    } catch (
                                                            java.lang.reflect
                                                                            .InvocationTargetException
                                                                    failure) {
                                                        throw failure.getCause();
                                                    }
                                                });
                                    } catch (java.lang.reflect.InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
        var metadata =
                new McpWorkspace(new Resources(new Jdbc(source), new byte[32], Set.of()), gateway);
        var first = metadata.list(owner, "", "http", "draft", 1, 12);
        assertEquals(13, first.path("total").asInt());
        assertEquals(12, first.path("items").size());
        assertEquals(1, queries.get(), "membership, total and metadata in one query");
        assertFalse(first.toString().contains("inputSchema"));
        assertFalse(first.toString().contains("tools.example"));
        queries.set(0);
        assertEquals(1, metadata.list(owner, "", "http", "draft", 2, 12).path("items").size());
        assertEquals(1, queries.get());
        queries.set(0);
        assertEquals(
                1,
                metadata.list(owner, "metadata_12", "http", "draft", 1, 12).path("total").asInt());
        assertEquals(1, queries.get());
        queries.set(0);
        assertTrue(metadata.list(owner, "not_found", "", "", 1, 12).path("items").isEmpty());
        assertEquals(1, queries.get());
        assertEquals(0, gateway.discovers.get());
        assertEquals(0, gateway.prepares.get());
        assertEquals(0, gateway.calls.get());
        assertTrue(gateway.audit.isEmpty());
    }

    @Test
    void listPreservesStoredHashValidationWithoutPerRowReads() throws Exception {
        String id = create("http");
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_res_version_view SET content_hash=? WHERE"
                                    + " resource_id=?",
                            "0".repeat(64),
                            id);
                    return null;
                });
        assertEquals(
                "MCP_WORKSPACE_HASH_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.list(owner, "", 1, 12))
                        .getMessage());
    }

    @Test
    void boundsMatchGatewayAndSuccessCannotMeanOnlyHttp200() throws Exception {
        var maximum = config("http");
        var tool = (ObjectNode) maximum.at("/tools/0");
        ((ObjectNode) tool.path("request")).put("timeoutMs", 30000);
        var mappings = tool.putArray("mappings");
        var fields = ((ObjectNode) tool.path("response")).putArray("fields");
        for (int i = 0; i < 100; i++) {
            mappings.add(
                    node(Map.of("from", "/value_" + i, "in", "query", "target", "value_" + i)));
            fields.add(node(Map.of("name", "value_" + i, "from", "/value_" + i)));
        }
        var success = (ObjectNode) tool.at("/response/success");
        var codes = success.putArray("statusCodes");
        var assertions = success.putArray("assertions");
        for (int i = 0; i < 20; i++) {
            codes.add(200 + i);
            assertions.add(node(Map.of("from", "/value_" + i, "operator", "exists")));
        }
        assertEquals(
                100,
                workspaces
                        .save(owner, null, null, maximum, "maxima")
                        .at("/limits/maxMappings")
                        .asInt());
        for (String badCase :
                List.of(
                        "timeout",
                        "mapping",
                        "fields",
                        "codes",
                        "status-range",
                        "assertions",
                        "empty-assertions")) {
            var invalid = (ObjectNode) maximum.deepCopy();
            switch (badCase) {
                case "timeout" ->
                        ((ObjectNode) invalid.at("/tools/0/request")).put("timeoutMs", 30001);
                case "mapping" ->
                        ((com.fasterxml.jackson.databind.node.ArrayNode)
                                        invalid.at("/tools/0/mappings"))
                                .add(
                                        node(
                                                Map.of(
                                                        "from", "/extra", "in", "query", "target",
                                                        "extra")));
                case "fields" ->
                        ((com.fasterxml.jackson.databind.node.ArrayNode)
                                        invalid.at("/tools/0/response/fields"))
                                .add(node(Map.of("name", "extra", "from", "/extra")));
                case "codes" ->
                        ((com.fasterxml.jackson.databind.node.ArrayNode)
                                        invalid.at("/tools/0/response/success/statusCodes"))
                                .add(220);
                case "status-range" ->
                        ((com.fasterxml.jackson.databind.node.ArrayNode)
                                        invalid.at("/tools/0/response/success/statusCodes"))
                                .set(0, node(300));
                case "assertions" ->
                        ((com.fasterxml.jackson.databind.node.ArrayNode)
                                        invalid.at("/tools/0/response/success/assertions"))
                                .add(node(Map.of("from", "/extra", "operator", "exists")));
                case "empty-assertions" ->
                        ((ObjectNode) invalid.at("/tools/0/response/success"))
                                .putArray("assertions");
                default -> throw new AssertionError();
            }
            assertEquals(
                    400,
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () ->
                                            workspaces.save(
                                                    owner,
                                                    null,
                                                    null,
                                                    invalid,
                                                    "invalid-" + badCase),
                                    badCase)
                            .status);
        }
        var incomplete = config("http");
        ((ObjectNode) incomplete.at("/tools/0")).remove("response");
        assertDoesNotThrow(
                () -> workspaces.save(owner, null, null, incomplete, "incomplete-draft"));
        assertEquals(0, gateway.calls.get());
    }

    @Test
    void schemaDepthIsBoundedBeforeRecursiveCompilation() throws Exception {
        var schema = McpWorkspace.object();
        var cursor = schema;
        for (int i = 0; i < 34; i++) cursor = cursor.putObject("properties").putObject("child");
        var invalid = config("http");
        ((ObjectNode) invalid.at("/tools/0")).set("outputSchema", schema);
        assertEquals(
                "MCP_SCHEMA_TOO_DEEP",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> workspaces.save(owner, null, null, invalid, "too-deep"))
                        .getMessage());
        var local = McpWorkspace.object().put("$ref", "#/$defs/example");
        assertEquals(
                "MCP_SCHEMA_REFERENCE_UNSUPPORTED",
                assertThrows(ConfigurationStore.Failure.class, () -> McpWorkspace.schema(local))
                        .getMessage());
    }

    @Test
    void actualWireDtosMatchSharedSchemasAcrossPublicationAndAllTestStates() throws Exception {
        var detail =
                new io.agentstudio.contracts.ContractValidator("mcp-workspace-detail.schema.json");
        var page = new io.agentstudio.contracts.ContractValidator("mcp-workspace-page.schema.json");
        var receipt =
                new io.agentstudio.contracts.ContractValidator(
                        "mcp-workspace-test-receipt.schema.json");
        String id = create("http");
        assertTrue(detail.valid(workspaces.detail(owner, id)));
        assertTrue(page.valid(workspaces.list(owner, "", 1, 12)));
        discover(id);
        assertTrue(detail.valid(workspaces.detail(owner, id)));
        assertTrue(detail.valid(workspaces.publish(owner, id, expected(id), "publish-wire")));
        var complete = workspaces.test(owner, id, request(id), "complete");
        assertTrue(receipt.valid(complete), complete.toString());
        gateway.toolError = true;
        assertTrue(receipt.valid(workspaces.test(owner, id, request(id), "business-error")));
        gateway.toolError = false;
        gateway.unknown = true;
        var unknown = workspaces.test(owner, id, request(id), "unknown");
        assertTrue(receipt.valid(unknown), unknown.toString());
        var wireUnknown = (ObjectNode) unknown.deepCopy();
        wireUnknown.put("error", "TOOL_RESULT_UNKNOWN");
        assertTrue(receipt.valid(wireUnknown), wireUnknown.toString());
        gateway.unknown = false;
        gateway.rejection = "MCP_CREDENTIAL_REVOKED";
        var denied = workspaces.test(owner, id, request(id), "revoked");
        assertEquals("failed", denied.path("state").asText());
        assertEquals("not_dispatched", denied.path("dispatchStatus").asText());
        assertTrue(receipt.valid(denied), denied.toString());
        gateway.rejection = null;
        String remote =
                workspaces
                        .save(owner, null, null, config("remote_mcp"), "remote-wire")
                        .at("/workspace/id")
                        .asText();
        discover(remote);
        var actual = workspaces.test(owner, remote, request(remote), "remote-call");
        var candidate =
                workspaces.candidate(
                        owner,
                        remote,
                        source(remote, actual.path("operationId").asText()),
                        "remote-candidate");
        var supplemented =
                workspaces.apply(
                        owner,
                        remote,
                        node(
                                Map.of(
                                        "expectedRevision",
                                        revision(remote),
                                        "candidateId",
                                        candidate.path("id").asText(),
                                        "schema",
                                        candidate.path("schema"))),
                        "supplement");
        assertTrue(detail.valid(supplemented), supplemented.toString());
        assertTrue(page.valid(workspaces.list(owner, "", 1, 12)));
    }
}
