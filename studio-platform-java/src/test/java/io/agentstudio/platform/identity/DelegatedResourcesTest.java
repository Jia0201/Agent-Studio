package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.applications.PublicationApi;
import io.agentstudio.platform.channels.ExperienceApplications;
import io.agentstudio.platform.channels.ExperienceApplicationsApi;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.WorkbenchApi;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.resources.McpWorkspace;
import io.agentstudio.platform.resources.McpWorkspaceApi;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillWorkspaceApi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;

class DelegatedResourcesTest {
    private final Accounts.Actor owner = actor("owner", "admin");
    private final Accounts.Actor reader = actor("reader", "member");
    private final String agent = id(), skill = id(), mcp = id(), experience = id();
    private Jdbc db;
    private RoleAccess roles;

    private static Accounts.Actor actor(String user, String role) {
        return new Accounts.Actor(
                user,
                "space",
                "tenant",
                role,
                role,
                role.equals("admin"),
                Passwords.digest("synthetic-" + user),
                "",
                "",
                "");
    }

    @BeforeEach
    void setup() throws Exception {
        var pool = new JdbcDataSource();
        pool.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(pool, PlatformSchema.CURRENT);
        roles = new RoleAccess(db);
        db.tx(
                c -> {
                    ProjectionFixture.install(c);
                    db.schema.createAccount(c, "owner", "a", "unused", "A", true, 1);
                    db.schema.createAccount(c, "reader", "b", "unused", "B", false, 1);
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_view (id,name,created_at) VALUES"
                                    + " ('tenant','租户',1)");
                    update(
                            c,
                            "INSERT INTO studio_org_space_view"
                                    + " (id,tenant_id,name,is_default,created_at) VALUES"
                                    + " ('space','tenant','空间',TRUE,1)");
                    for (var user : List.of(owner, reader)) {
                        update(
                                c,
                                "INSERT INTO studio_org_tenant_member_view (tenant_id,user_id,role)"
                                        + " VALUES ('tenant',?,?)",
                                user.userId(),
                                user.tenantRole());
                        update(
                                c,
                                "INSERT INTO studio_org_space_member_view (space_id,user_id,role)"
                                        + " VALUES ('space',?,?)",
                                user.userId(),
                                user.role());
                    }
                    long now = System.currentTimeMillis();
                    for (var actor : List.of(owner, reader))
                        update(
                                c,
                                "INSERT INTO studio_auth_session_view"
                                        + " (token_hash,user_id,space_id,expires_at,last_seen)"
                                        + " VALUES (?,?,'space',?,?)",
                                actor.sessionHash(),
                                actor.userId(),
                                now + 3600000,
                                now);
                    update(
                            c,
                            "INSERT INTO studio_agent_app_view"
                                + " (tenant_id,workspace_id,agent_id,current_revision,created_by)"
                                + " VALUES ('tenant','space',?,1,'owner')",
                            agent);
                    update(
                            c,
                            "INSERT INTO studio_agent_release_view"
                                + " (id,tenant_id,space_id,user_id,agent_id,version_number,configuration_revision,"
                                + "configuration_hash,application_version_id,load_receipt_json,created_at)"
                                + " VALUES"
                                + " ('publication','tenant','space','owner',?,1,1,'hash','configuration',?,1000)",
                            agent,
                            document(c, "{}"));
                    update(
                            c,
                            "INSERT INTO studio_skill_detail"
                                    + " (version_id,skill_name,skill_type,publish_state)"
                                    + " VALUES (?,'Skill','instruction','published')",
                            resource(c, skill, "agent-resource"));
                    String mcpInsert =
                            "INSERT INTO studio_mcp_detail"
                                + " (version_id,config_name,source_type,enabled_count,publish_state,workspace_id,publication_no)"
                                + " VALUES (?,'Tool','remote',1,'published',?,?)";
                    update(c, mcpInsert, resource(c, mcp, "mcp-workspace"), null, null);
                    update(c, mcpInsert, resource(c, id(), "mcp-workspace-publication"), mcp, 4);
                    update(
                            c,
                            "INSERT INTO studio_experience_app"
                                + " (version_id,app_name,home_id,application_id,is_enabled,publication_no,published_ms)"
                                + " VALUES (?,'App','home',?,0,3,NULL)",
                            resource(c, experience, "experience"),
                            agent);
                    return null;
                });
    }

    private String resource(Connection c, String key, String kind) throws Exception {
        String version = id();
        update(
                c,
                "INSERT INTO studio_res_item_view"
                        + " (id,tenant_id,space_id,owner_id,kind,revision,created_at) VALUES"
                        + " (?,'tenant','space','owner',?,1,10)",
                key,
                kind);
        update(
                c,
                "INSERT INTO studio_res_version_view"
                        + " (id,resource_id,revision,body_json,content_hash,created_at)"
                        + " VALUES (?,?,1,?,'hash',1000)",
                version,
                key,
                document(c, "{}"));
        return version;
    }

    private void forbidden(Executable task) {
        assertEquals(403, assertThrows(ConfigurationStore.Failure.class, task).status);
    }

    private String grant(String scope, List<String> permissions, Map<String, List<String>> targets)
            throws Exception {
        var input =
                node(
                        Map.of(
                                "scope",
                                scope,
                                "name",
                                "审阅",
                                "permissions",
                                permissions,
                                "resourceIds",
                                List.of()));
        if (!targets.isEmpty())
            ((com.fasterxml.jackson.databind.node.ObjectNode) input)
                    .set("resourceGrants", node(targets));
        String role = node(roles.create(owner, input)).path("roleId").asText();
        roles.change(owner, scope, role, "reader", true);
        return role;
    }

    @Test
    void roleAdministrationRequiresAnActiveSessionAndFreshAuthority() throws Exception {
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_iam_user_view SET platform_admin=FALSE WHERE"
                                    + " id='owner'"));
        forbidden(() -> roles.list(owner, "platform"));
        assertNotNull(roles.list(owner, "space"));
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_auth_session_view SET revoked=TRUE WHERE"
                                    + " user_id='owner'"));
        var failure =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () -> grant("space", List.of("space.roles.review"), Map.of()));
        assertEquals(401, failure.status);
        assertTrue(db.read(c -> rows(c, "SELECT * FROM studio_iam_role")).isEmpty());
    }

    @Test
    void typedReadRequiresBothPermissionsOnOneRoleAndOnlyExposesPublishedMetadata()
            throws Exception {
        var ids =
                Map.of(
                        "agent",
                        List.of(agent),
                        "skill",
                        List.of(skill),
                        "mcp",
                        List.of(mcp),
                        "experience",
                        List.of(experience));
        String role =
                grant(
                        "space",
                        ids.keySet().stream().map(k -> "space." + k + ".summary.read").toList(),
                        ids);
        var summary = new ContractValidator("iam-summary.v1.schema.json");
        for (var type : DelegatedResources.values()) {
            String kind = type.name().toLowerCase(java.util.Locale.ROOT);
            String target = ids.get(kind).get(0);
            var item = type.summary(db, reader, target);
            assertTrue(summary.valid(item), item.toString());
            assertEquals(1, item.path("items").size());
            assertEquals(
                    switch (type) {
                        case EXPERIENCE -> "3";
                        case MCP -> "4";
                        default -> "1";
                    },
                    item.at("/items/0/version").asText());
            forbidden(() -> type.summary(db, reader, id()));
            forbidden(() -> type.summary(db, owner, target));
        }
        db.tx(
                c ->
                        update(
                                c,
                                "DELETE FROM studio_iam_role_permission WHERE role_id=? AND"
                                        + " permission_code='space.agent.summary.read'",
                                role));
        forbidden(() -> DelegatedResources.AGENT.summary(db, reader, agent));
        roles.change(owner, "space", role, "reader", false);
        forbidden(() -> DelegatedResources.SKILL.summary(db, reader, skill));
    }

    @Test
    void noDelegationOfOthersPrivateResourcesOrWrongTypeAndNoPartialWrite() throws Exception {
        db.tx(c -> update(c, "UPDATE studio_agent_app_view SET created_by='reader'"));
        forbidden(
                () ->
                        grant(
                                "space",
                                List.of("space.agent.summary.read"),
                                Map.of("agent", List.of(agent))));
        forbidden(
                () ->
                        grant(
                                "space",
                                List.of("space.skill.summary.read"),
                                Map.of("skill", List.of(mcp))));
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_res_item_view SET tenant_id='other' WHERE id=?",
                                skill));
        forbidden(
                () ->
                        grant(
                                "space",
                                List.of("space.skill.summary.read"),
                                Map.of("skill", List.of(skill))));
        assertTrue(db.read(c -> rows(c, "SELECT * FROM studio_iam_role")).isEmpty());
    }

    @Test
    void membershipTargetAndScopeAreRechecked() throws Exception {
        grant("space", List.of("space.skill.summary.read"), Map.of("skill", List.of(skill)));
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_res_item_view SET owner_id='someone-else' WHERE"
                                    + " id=?",
                                skill));
        forbidden(() -> DelegatedResources.SKILL.summary(db, reader, skill));
        db.tx(c -> update(c, "UPDATE studio_res_item_view SET owner_id='owner' WHERE id=?", skill));
        db.tx(
                c ->
                        update(
                                c,
                                "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE"
                                        + " user_id='reader'"));
        forbidden(() -> DelegatedResources.SKILL.summary(db, reader, skill));
    }

    @Test
    void reviewIsScopedWithoutAnyAssignmentOrAdministrativeAuthority() throws Exception {
        var contract = new ContractValidator("iam-review.v1.schema.json");
        for (var scope : List.of("space", "tenant", "platform")) {
            forbidden(() -> roles.review(reader, scope));
            String role = grant(scope, List.of(scope + ".roles.review"), Map.of());
            var review = node(roles.review(reader, scope));
            assertTrue(contract.valid(review), review.toString());
            assertEquals(scope + ".roles.review", review.at("/items/0/permissions/0").asText());
            forbidden(() -> roles.list(reader, scope));
            roles.change(owner, scope, role, null, false);
            forbidden(() -> roles.review(reader, scope));
        }
    }

    @Test
    void existingBusinessHandlersAuthorizeEachSummaryAndStopOnRevocation() throws Exception {
        var store = new ConfigurationStore(db.source, PlatformSchema.CURRENT);
        var resources = new Resources(db, new byte[32], java.util.Set.of());
        var publications = new PublicationApi(store, resources, null);
        var skills = new SkillWorkspaceApi(resources, null, null);
        var workspaces = new McpWorkspaceApi(new McpWorkspace(resources, null));
        var experiences =
                new ExperienceApplicationsApi(
                        new ExperienceApplications(
                                resources, store, null, () -> false, () -> false, () -> false));
        var routes =
                List.<WorkbenchApi.AuthenticatedRoute>of(
                        publications::handle,
                        skills::handle,
                        workspaces::handle,
                        experiences::handle);
        var targets =
                Map.of(
                        "agent",
                        List.of(agent),
                        "skill",
                        List.of(skill),
                        "mcp",
                        List.of(mcp),
                        "experience",
                        List.of(experience));
        var paths =
                Map.of(
                        "agent", "/api/agent-applications/" + agent + "/versions",
                        "skill", "/api/skill-workspaces/" + skill + "/versions",
                        "mcp", "/api/studio/mcp-workspaces/" + mcp + "/versions",
                        "experience", "/api/studio/experiences/" + experience);
        var role =
                grant(
                        "space",
                        targets.keySet().stream().map(k -> "space." + k + ".summary.read").toList(),
                        targets);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        // Only authentication is fixed. Each handler receives a real URI and the live reader.
        server.createContext(
                "/",
                x -> {
                    try {
                        for (var route : routes) {
                            var result = route.handle(x, reader);
                            if (result == null) continue;
                            byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(result.body());
                            x.sendResponseHeaders(result.status(), bytes.length);
                            x.getResponseBody().write(bytes);
                            return;
                        }
                        x.sendResponseHeaders(404, -1);
                    } catch (ConfigurationStore.Failure error) {
                        x.sendResponseHeaders(error.status, -1);
                    } catch (Exception unexpected) {
                        x.sendResponseHeaders(500, -1);
                    } finally {
                        x.close();
                    }
                });
        server.start();
        try {
            var client = HttpClient.newHttpClient();
            var summary = new ContractValidator("iam-summary.v1.schema.json");
            for (int expected : List.of(200, 403)) {
                if (expected == 403) roles.change(owner, "space", role, "reader", false);
                for (var entry : paths.entrySet()) {
                    var uri =
                            URI.create(
                                    "http://127.0.0.1:"
                                            + server.getAddress().getPort()
                                            + entry.getValue()
                                            + "?view=summary");
                    var reply =
                            client.send(
                                    HttpRequest.newBuilder(uri)
                                            .timeout(Duration.ofSeconds(10))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(expected, reply.statusCode(), entry.getKey());
                    if (expected == 200) {
                        var value = ConfigurationStore.JSON.readTree(reply.body());
                        assertTrue(summary.valid(value));
                        assertEquals(entry.getKey(), value.path("kind").asText());
                        assertEquals(
                                targets.get(entry.getKey()).get(0),
                                value.path("resourceId").asText());
                    }
                }
            }
        } finally {
            server.stop(0);
        }
    }
}
