package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.ResourceDetails;
import io.agentstudio.platform.resources.*;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Set;

/** Runs only in the disposable platform catalog created by PlatformMigrationTest. No network calls. */
public final class MigratedResourcesFixture {
    private MigratedResourcesFixture() {}

    public static void verify(Jdbc db, Accounts.Actor admin) throws Exception {
        assertNotNull(db);
        String application =
                db.read(
                        c -> {
                            assertTrue(c.getCatalog().matches("studio_fixture_[a-z0-9]+_new"));
                            return text(
                                    one(
                                            c,
                                            "SELECT agent_id FROM studio_agent_app_view WHERE tenant_id=?"
                                                + " AND workspace_id=? AND created_by=? LIMIT 1",
                                            admin.tenantId(),
                                            admin.spaceId(),
                                            admin.userId()),
                                    "agent_id");
                        });
        assertFalse(application.isEmpty());
        var resources = new Resources(db, new byte[32], Set.of());
        var skill =
                (ObjectNode)
                        JSON.readTree(
                                """
                                {"name":"FixtureSkill","skillType":"instruction","description":"",
                                 "basePublishedRevision":0,"publishedRevision":0,"entrypoint":null,
                                 "files":[{"path":"SKILL.md","size":0,"text":true}]}
                                """);
        skill.put("skillId", id());
        ((ObjectNode) skill.at("/files/0")).put("sha256", Passwords.digest(""));
        var saved = save(resources, admin, "skill-workspace", skill);
        String skillResource = saved.path("id").asText();
        var changed = skill.deepCopy().put("description", "修改后的说明");
        changed.remove("skillType");
        var next =
                db.tx(c -> resources.save(c, admin, "skill-workspace", skillResource, changed, 1L));
        assertEquals(2L, next.path("revision").asLong());
        assertNotEquals(saved.path("versionId"), next.path("versionId"));
        var original =
                db.read(c -> resources.get(c, admin, "skill-workspace", skillResource, 1L, false));
        assertEquals("", original.path("description").asText());
        assertEquals("instruction", original.path("skillType").asText());
        assertEquals(saved.path("contentHash"), original.path("contentHash"));
        assertFalse(next.has("skillType"));
        assertTrue(original.at("/files/0/size").isInt());
        assertEquals(0, original.at("/files/0/size").intValue());
        assertTrue(original.path("entrypoint").isNull());
        var conflict =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () ->
                                db.tx(
                                        c ->
                                                resources.save(
                                                        c,
                                                        admin,
                                                        "skill-workspace",
                                                        skillResource,
                                                        skill,
                                                        1L)));
        assertEquals(409, conflict.status);

        var home =
                (ObjectNode)
                        JSON.readTree(
                                """
{"document":{"name":"FixtureHome","title":"测试首页","description":"",
 "style":"chatgpt","inputPlaceholder":"提问","showHistory":true,
 "showAttachments":false,"showVoice":false,"questions":["问题一","问题二"]}}
""");
        ((ObjectNode) home.path("document")).put("applicationId", application);
        var savedHome = save(resources, admin, "mobile-home", home);
        var experience = JSON.createObjectNode().put("enabled", false).putNull("publication");
        experience
                .putObject("draft")
                .put("name", "FixtureExperience")
                .put("homeId", savedHome.path("id").asText())
                .put("applicationId", application);
        var experienceRow = save(resources, admin, "experience", experience);
        assertFalse(experienceRow.path("enabled").asBoolean(true));
        assertTrue(experienceRow.path("publication").isNull());

        for (String name : new String[] {"FixtureMcp_A", "FixtureMcp_B", "FixtureMcpX"}) {
            var workspace =
                    (ObjectNode)
                            JSON.readTree(
                                    """
{"publicationCounter":0,"publication":null,"catalog":null,
 "configuration":{"sourceType":"remote_mcp","authentication":{"type":"none"},
  "connection":{"transport":"streamable-http","url":"https://fixture.invalid/mcp"},
  "tools":[{"name":"lookup","enabled":false}]}}
""");
            var config = (ObjectNode) workspace.path("configuration");
            config.put("name", name);
            workspace
                    .put("name", name)
                    .put("configurationDigest", Passwords.digest(config.toString()));
            save(resources, admin, "mcp-workspace", workspace);
        }

        var scope = WorkspaceScope.member(admin);
        var skills =
                new SkillWorkspaceApi(
                        resources, null, new SkillWorkspaceChecks(null, Set.of(), false));
        var result =
                (JsonNode)
                        skills.directory(
                                        new Query(
                                                "search=fixtureskill&pageSize=12&page=1"),
                                        scope)
                                .body();
        assertEquals(1L, result.path("total").asLong());
        assertEquals("2", result.at("/items/0/draftRevision").asText());
        assertEquals("0", result.at("/items/0/publishedRevision").asText());
        assertEquals("修改后的说明", result.at("/items/0/description").asText());
        assertFalse(result.at("/items/0").has("skillType"));

        var mcp =
                new McpWorkspaceApi(
                        new McpWorkspace(resources, (PlatformMcpWorkspaceGateway) null));
        String filter = "search=FixtureMcp_&sourceType=remote_mcp&status=draft&pageSize=1&page=";
        var first = (JsonNode) mcp.directory(new Query(filter + 1), scope).body();
        var second = (JsonNode) mcp.directory(new Query(filter + 2), scope).body();
        var past = (JsonNode) mcp.directory(new Query(filter + 3), scope).body();
        for (var page : new JsonNode[] {first, second, past})
            assertEquals(2, page.path("total").asInt());
        assertTrue(past.path("items").isEmpty());
        assertEquals(
                Set.of("FixtureMcp_A", "FixtureMcp_B"),
                Set.of(first.at("/items/0/name").asText(), second.at("/items/0/name").asText()));
        assertEquals(0, first.at("/items/0/toolsEnabled").asInt(-1));
        assertTrue(first.at("/items/0/publishedVersion").isNull());

        var other =
                new Accounts.Actor(
                        admin.userId(),
                        id(),
                        admin.tenantId(),
                        "member",
                        "member",
                        false,
                        "",
                        "",
                        "",
                        "");
        var denied =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () -> mcp.directory(new Query(filter + 1), WorkspaceScope.member(other)));
        assertEquals(403, denied.status);
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> resources.get(other, "skill-workspace", skillResource))
                        .status);
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        db.tx(
                                                c ->
                                                        resources.save(
                                                                c,
                                                                other,
                                                                "skill-workspace",
                                                                null,
                                                                skill,
                                                                null)))
                        .status);
    }

    private static JsonNode save(
            Resources resources, Accounts.Actor actor, String kind, ObjectNode body)
            throws Exception {
        var created = resources.db.tx(c -> resources.save(c, actor, kind, null, body, null));
        return resources.db.read(
                c -> {
                    var actual =
                            resources.get(c, actor, kind, created.path("id").asText(), null, false);
                    assertEquals(1L, actual.path("revision").asLong());
                    assertEquals(
                            Passwords.digest(body.toString()), actual.path("contentHash").asText());
                    body.fields()
                            .forEachRemaining(
                                    f -> assertEquals(f.getValue(), actual.get(f.getKey())));
                    ResourceDetails.verify(c, actual.path("versionId").asText(), kind, body);
                    return actual;
                });
    }

    /** Only the URI and response headers are needed by the actual directory handlers. */
    private static final class Query extends HttpExchange {
        private final URI uri;
        private final Headers response = new Headers();

        Query(String query) {
            uri = URI.create("/?" + query);
        }

        public Headers getResponseHeaders() {
            return response;
        }

        public URI getRequestURI() {
            return uri;
        }

        public String getRequestMethod() {
            return "GET";
        }

        public void close() {}

        public Headers getRequestHeaders() {
            throw new UnsupportedOperationException();
        }

        public HttpContext getHttpContext() {
            throw new UnsupportedOperationException();
        }

        public InputStream getRequestBody() {
            throw new UnsupportedOperationException();
        }

        public OutputStream getResponseBody() {
            throw new UnsupportedOperationException();
        }

        public void sendResponseHeaders(int status, long length) {
            throw new UnsupportedOperationException();
        }

        public InetSocketAddress getRemoteAddress() {
            throw new UnsupportedOperationException();
        }

        public int getResponseCode() {
            throw new UnsupportedOperationException();
        }

        public InetSocketAddress getLocalAddress() {
            throw new UnsupportedOperationException();
        }

        public String getProtocol() {
            throw new UnsupportedOperationException();
        }

        public Object getAttribute(String name) {
            throw new UnsupportedOperationException();
        }

        public void setAttribute(String name, Object value) {
            throw new UnsupportedOperationException();
        }

        public void setStreams(InputStream in, OutputStream out) {
            throw new UnsupportedOperationException();
        }

        public HttpPrincipal getPrincipal() {
            throw new UnsupportedOperationException();
        }
    }
}
