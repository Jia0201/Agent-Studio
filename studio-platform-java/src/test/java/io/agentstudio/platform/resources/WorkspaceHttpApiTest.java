package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** Actual account/router HTTP boundary; H2, memory blobs and a controlled gateway only. */
public class WorkspaceHttpApiTest {
    public static final String ORIGIN = "http://127.0.0.1:5180";
    static final String MCP = "/api/studio/mcp-workspaces", SKILLS = "/api/skill-workspaces";
    public McpWorkspaceTest fixture;
    public PlatformServer server;
    public String base;
    public HttpClient manager, anonymous = HttpClient.newHttpClient();

    public @BeforeEach void setup() throws Exception {
        fixture = new McpWorkspaceTest();
        fixture.setup();
        var api =
                new WorkbenchFixture(
                        new Accounts(fixture.db, true), fixture.resources, Set.of(ORIGIN), false);
        api.mcpWorkspaces = new McpWorkspaceApi(fixture.workspaces);
        api.mcpCredentials = new McpWorkspaceCredentialApi(fixture.resources);
        api.runtimeResources = new RuntimeResourcesApi(fixture.resources);
        var objects = new HashMap<String, byte[]>();
        var blobs =
                new SkillPackagesApi.Blobs() {
                    public void put(String key, byte[] bytes) {
                        objects.put(key, bytes.clone());
                    }

                    public byte[] get(String key) {
                        return objects.get(key).clone();
                    }
                };
        api.skillWorkspaces =
                new SkillWorkspaceApi(
                        fixture.resources, blobs, new SkillWorkspaceChecks(null, Set.of()));
        server =
                new PlatformServer(
                        0, new ConfigurationStore(fixture.db.source), Map.of(), null, api.build());
        server.start();
        base = "http://127.0.0.1:" + server.port();
        manager =
                HttpClient.newBuilder()
                        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                        .build();
        var captcha =
                body(200, request(manager, "GET", "/api/auth/captcha", null, null, null, null));
        body(
                200,
                request(
                        manager,
                        "POST",
                        "/api/auth/login/password",
                        Map.of(
                                "phone",
                                "19900000921",
                                "password",
                                "Controlled-mcp-workspace-only",
                                "challengeId",
                                captcha.path("challengeId").asText(),
                                "captcha",
                                "T3ST"),
                        null,
                        null,
                        ORIGIN));
    }

    public @AfterEach void stop() {
        if (server != null) server.close();
    }

    HttpResponse<String> request(
            HttpClient client,
            String method,
            String path,
            Object payload,
            String key,
            String revision,
            String origin)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json");
        if (key != null) builder.header("Idempotency-Key", key);
        if (revision != null) builder.header("If-Match", revision);
        if (origin != null) builder.header("Origin", origin).header("X-Studio-Request", "1");
        builder.method(
                method,
                payload == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json(payload)));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    public HttpResponse<String> send(
            String method, String path, Object payload, String key, String revision)
            throws Exception {
        return request(manager, method, path, payload, key, revision, ORIGIN);
    }

    public JsonNode body(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        return ConfigurationStore.JSON.readTree(response.body());
    }

    @Test
    void memoryHttpEditsCreateVersionsAndCannotRetargetOrRewriteOldContent() throws Exception {
        String app =
                body(
                                201,
                                send(
                                        "POST",
                                        "/v2/agents",
                                        ConfigurationStore.JSON.readTree(
                                                ConfigurationApiTest.DEFINITION),
                                        "memory-app",
                                        null))
                        .path("id")
                        .asText();
        var manifest =
                Map.of("applicationId", app, "memberKey", "agent", "text", "Original reference");
        var created =
                body(
                        201,
                        send(
                                "POST",
                                "/api/agent-resources",
                                Map.of("type", "memory", "name", "Reference", "manifest", manifest),
                                null,
                                null));
        String path = "/api/agent-resources/" + created.path("id").asText();
        body(401, request(anonymous, "GET", path, null, null, null, null));
        var edited =
                Map.of(
                        "expectedRevision",
                        1,
                        "manifest",
                        Map.of(
                                "applicationId",
                                app,
                                "memberKey",
                                "agent",
                                "text",
                                "Updated reference"));
        body(403, request(manager, "PATCH", path, edited, null, null, "https://other.example"));
        var updated = body(200, send("PATCH", path, edited, null, null));
        assertEquals(2, updated.path("revision").asInt());
        assertEquals(
                "Updated reference",
                body(200, send("GET", path, null, null, null)).at("/manifest/text").asText());
        assertEquals(
                "Original reference",
                body(200, send("GET", path + "/versions/1", null, null, null))
                        .at("/manifest/text")
                        .asText());
        body(409, send("PATCH", path, edited, null, null));
        var retarget =
                Map.of(
                        "expectedRevision",
                        2,
                        "manifest",
                        Map.of(
                                "applicationId",
                                UUID.randomUUID().toString(),
                                "memberKey",
                                "agent",
                                "text",
                                "Moved"));
        assertEquals(
                "MEMORY_BINDING_IMMUTABLE",
                body(409, send("PATCH", path, retarget, null, null)).path("error").asText());
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_res_item_view SET owner_id=? WHERE id=?",
                            UUID.randomUUID().toString(),
                            created.path("id").asText());
                    return null;
                });
        body(404, send("GET", path, null, null, null));
        body(404, send("PATCH", path, edited, null, null));
    }

    @Test
    void mcpDeletionRequiresRevisionAndCanReplayTheReceipt() throws Exception {
        var created = body(201, send("POST", MCP, fixture.config("http"), "create-delete", null));
        String path = MCP + "/" + created.at("/workspace/id").asText();
        String revision = created.at("/draft/revision").asText();
        body(428, send("DELETE", path, null, "delete", null));
        body(409, send("DELETE", path, null, "stale-delete", "99"));
        var receipt = body(200, send("DELETE", path, null, "delete", revision));
        assertTrue(receipt.path("deleted").asBoolean());
        assertEquals(receipt, body(200, send("DELETE", path, null, "delete", revision)));
        body(404, send("GET", path, null, null, null));
    }

    @Test
    void skillAndMcpDirectoriesSharePageSizesIncludingOlderBookmarks() throws Exception {
        for (String path : List.of(MCP, SKILLS)) {
            var first = body(200, send("GET", path, null, null, null));
            assertEquals(12, first.path("pageSize").asInt());
            for (int size : List.of(12, 24, 48, 10, 20, 50, 100)) {
                var page = body(200, send("GET", path + "?pageSize=" + size, null, null, null));
                assertEquals(size, page.path("pageSize").asInt());
                assertEquals(first.path("total"), page.path("total"));
            }
            body(400, send("GET", path + "?pageSize=101", null, null, null));
        }
    }

    @Test
    void accountAuthenticationCsrfAndConditionalWritesApplyToNewWorkspaceRoutes() throws Exception {
        for (String path : List.of(MCP, SKILLS, "/api/studio/mcp-credentials")) {
            body(401, request(anonymous, "GET", path, null, null, null, null));
            body(
                    403,
                    request(
                            manager,
                            "POST",
                            path,
                            Map.of(),
                            "denied",
                            null,
                            "https://other.example"));
        }
        var credential =
                body(
                        201,
                        send(
                                "POST",
                                "/api/studio/mcp-credentials",
                                Map.of(
                                        "name",
                                        "Controlled",
                                        "secret",
                                        "controlled-http-private-secret"),
                                "credential-http",
                                null));
        assertEquals("1", credential.path("revision").asText());
        assertFalse(credential.toString().contains("controlled-http-private-secret"));
        assertFalse(
                body(200, send("GET", "/api/studio/mcp-credentials", null, null, null))
                        .toString()
                        .contains("controlled-http-private-secret"));
        var config = fixture.config("remote_mcp");
        var created = body(201, send("POST", MCP, config, "create-http", null));
        String id = created.at("/workspace/id").asText();
        assertFalse(id.isBlank());
        assertEquals("1", created.at("/draft/revision").asText());
        body(428, send("PATCH", MCP + "/" + id, config, "missing-revision", null));
        var edited =
                body(
                        200,
                        send(
                                "PATCH",
                                MCP + "/" + id,
                                config.deepCopy().put("name", "Updated"),
                                "edit-http",
                                "\"1\""));
        assertEquals("2", edited.at("/draft/revision").asText());
        body(409, send("PATCH", MCP + "/" + id, config, "stale-http", "1"));
        assertEquals(
                1,
                body(200, send("GET", MCP + "?search=Updated&page=1&pageSize=12", null, null, null))
                        .path("total")
                        .asInt());
        body(400, send("GET", MCP + "?page=-1", null, null, null));
        assertEquals(0, fixture.gateway.calls.get());
    }

    @Test
    void unknownHttpCallReturnsStableReceiptAndReadsDoNotDispatchAgain() throws Exception {
        var created =
                body(201, send("POST", MCP, fixture.config("remote_mcp"), "create-unknown", null));
        String path = MCP + "/" + created.at("/workspace/id").asText();
        var discovered =
                body(
                        200,
                        send(
                                "POST",
                                path + "/discover",
                                Map.of("expectedRevision", "1"),
                                "discover-http",
                                null));
        fixture.gateway.unknown = true;
        var input =
                node(
                        Map.of(
                                "expectedRevision",
                                discovered.at("/draft/revision").asText(),
                                "tool",
                                "lookup",
                                "arguments",
                                Map.of("offset", 0, "enabled", false, "text", "")));
        var unknown = body(409, send("POST", path + "/test-calls", input, "unknown-http", null));
        assertEquals("unknown", unknown.path("state").asText());
        assertEquals("TOOL_RESULT_UNKNOWN", unknown.path("error").asText());
        String operation = unknown.path("operationId").asText();
        assertFalse(operation.isBlank());
        assertEquals(
                operation,
                body(
                                200,
                                send(
                                        "GET",
                                        path + "/test-calls?requestKey=unknown-http",
                                        null,
                                        null,
                                        null))
                        .path("operationId")
                        .asText());
        assertEquals(
                operation,
                body(200, send("GET", path + "/test-calls/" + operation, null, null, null))
                        .path("operationId")
                        .asText());
        body(409, send("POST", path + "/test-calls", input, "unknown-http", null));
        assertEquals(1, fixture.gateway.calls.get());
        assertEquals(1, fixture.gateway.effects.get());
        assertEquals(0, fixture.gateway.arguments.path("offset").asInt(-1));
        assertFalse(fixture.gateway.arguments.path("enabled").asBoolean(true));
    }

    @Test
    void skillDraftSaveAndPublicationAreDistinctThroughActualHttpRoutes() throws Exception {
        var document =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", "http_skill")
                        .put("description", "Controlled instruction")
                        .put("skillType", "instruction");
        document.putArray("files")
                .add(
                        SkillWorkspaceFiles.file(
                                "SKILL.md",
                                "# Safe instructions\nUse the stated policy.\n"
                                        .getBytes(StandardCharsets.UTF_8)));
        var saved = body(201, send("POST", SKILLS, document, "new-skill-http", null));
        String path = SKILLS + "/" + saved.path("id").asText();
        String createdAt = body(200, send("GET", SKILLS, null, null, null)).at("/items/0/createdAt").asText();
        assertEquals(createdAt, java.time.Instant.parse(createdAt).toString());
        assertEquals(
                0,
                body(200, send("GET", path + "/versions", null, null, null)).path("items").size());
        var detail = body(200, send("GET", path, null, null, null));
        var edit = SkillWorkspaceApi.extract(detail);
        edit.put("expectedRevision", detail.path("draftRevision").asText())
                .put("description", "Saved independently");
        var updated = body(200, send("PUT", path, edit, "save-skill-http", null));
        assertNotEquals(detail.path("draftRevision"), updated.path("draftRevision"));
        body(409, send("PUT", path, edit, "stale-skill-http", null));
        var current = body(200, send("GET", path, null, null, null));
        var publish =
                Map.of(
                        "expectedRevision",
                        current.path("draftRevision").asText(),
                        "contentDigest",
                        current.path("contentDigest").asText());
        var released =
                body(200, send("POST", path + "/publish", publish, "publish-skill-http", null));
        assertEquals("1", released.path("version").asText());
        assertEquals(
                released,
                body(200, send("POST", path + "/publish", publish, "publish-skill-http", null)));
        assertEquals(
                1,
                body(200, send("GET", path + "/versions", null, null, null)).path("items").size());
        var page = body(200, send("GET", SKILLS + "?page=1&pageSize=12&search=http_skill&type=instruction",
                null, null, null));
        assertEquals(1, page.path("total").asInt());
        var skill = page.at("/items/0");
        assertEquals(createdAt, skill.path("createdAt").asText());
        var versions = "\"" + skill.path("draftRevision").asText() + ":" + skill.path("publishedRevision").asText() + "\"";
        body(428, send("DELETE", path, null, "remove", null));
        for (var invalid : List.of("3:1", "\"0:0\"", "\"3:01\"", "W/\"3:1\"", "\"3:1\", \"3:1\"", "*"))
            body(400, send("DELETE", path, null, "remove", invalid));
        body(400, send("DELETE", path, null, null, versions));
        body(409, send("DELETE", path, null, "remove", "\"3:0\""));
        var deleted = body(200, send("DELETE", path, null, "remove", versions));
        assertTrue(deleted.path("ok").asBoolean());
        assertEquals(deleted, body(200, send("DELETE", path, null, "remove", versions)));
        body(404, send("GET", path, null, null, null));
        assertEquals(0, body(200, send("GET", SKILLS, null, null, null)).path("total").asInt());
    }
}
