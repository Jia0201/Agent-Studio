package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.StrategyDataPlaneCheck;
import io.agentstudio.platform.compilation.CompiledTeamDefinition;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** Same HTTP handlers and SQL writers on H2 and the isolated MySQL 8 rehearsal.
 * The first builder response, MCP resolution and external registration are controlled. */
class AgentCreationFlowTest {
    private static final String MODEL = "http://127.0.0.1:18107/v1";
    private static final String MCP = "http://127.0.0.1:18106/mcp";

    @Test
    void relationalStorageRoundTrip() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var c = ds.getConnection()) {
            ProjectionFixture.install(c);
        }
        exercise(new Jdbc(ds, PlatformSchema.CURRENT), null, false);
    }

    static void exercise(Jdbc db) throws Exception {
        boolean browser = "true".equals(System.getenv("STUDIO_FIXTURE_BROWSER"));
        boolean dataPlane = browser && System.getenv("STUDIO_FIXTURE_DP_CP") != null;
        try (var model = dataPlane ? new ControlledStrategyModel() : null) {
            exercise(db, model, browser);
        }
    }

    private static void exercise(Jdbc db, ControlledStrategyModel controlled, boolean browser) throws Exception {
        String endpoint = controlled == null ? MODEL : controlled.endpoint();
        var accounts = new Accounts(db, true);
        String phone = "19900000652", password = Passwords.token();
        accounts.bootstrap(phone, password, "合成策略验收");
        var resources = new Resources(db, new byte[32], Set.of(endpoint, MCP));
        var store = new ConfigurationStore(db.source, db.schema)
                .freezeWith(new ExecutionResources(resources)::freezeDefinition);
        var routes = new WorkbenchFixture(accounts, resources, Set.of("http://127.0.0.1:5180"), false);
        routes.agentApplications = new AgentApplicationsApi(store, resources, null);
        routes.builder = new AgentBuilderApi(routes.agentApplications, null);
        if (browser) {
            routes.creationDirectories(store);
        }
        try (routes; var server = new PlatformServer(0, store, Map.of(), null, routes.build())) {
            var client = new AccountsApiTest();
            client.server = server;
            server.start();
            client.resetClient();
            client.login(phone, password);
            var actor = accounts.authenticate(client.session());
            var p = actor.principal();
            var connection = node(resources.customConnection(actor, node(Map.of(
                    "name", "受控模型", "protocol", "openai", "baseUrl", endpoint,
                    "credentialAlias", "fixture", "apiKey", "not-a-live-credential"))));
            String model = resources.deployment(actor, null, node(Map.of(
                    "name", "受控模型", "model", "controlled-model",
                    "providerId", connection.path("providerId").asText(),
                    "credentialId", connection.path("credentialId").asText(),
                    "capabilities", Map.of("operations", List.of("chat"),
                            "parameters", List.of("temperature")),
                    "parameters", Map.of("temperature", 0)))).path("id").asText();
            String skill = resources.agentResource(actor, node(Map.of("type", "skill", "name", "受控指令",
                    "manifest", Map.of("name", "instructions", "instructions", "合成说明",
                            "executionMode", "instruction_only", "scriptsDeclared", false))))
                    .path("versionId").asText();
            String mcp = resources.agentResource(actor, node(Map.of("type", "mcp", "name", "受控查询",
                    "manifest", Map.of("url", MCP, "transport", "streamable-http",
                            "readOnly", true, "allowedTools", List.of("lookup_order")))))
                    .path("versionId").asText();
            assertFalse(skill.isEmpty() || mcp.isEmpty() || model.isEmpty());
            var policy = (ObjectNode) ConfigurationStore.JSON.readTree("""
                    {"mode":"plan","collaboration":"teams","leader":"reviewer",
                     "maxIterations":12,"timeoutSeconds":80,"maxTokens":0,
                     "steps":6,"replans":2,"replan":true,"showProgress":false,
                     "shareProgress":true,"discussion":true,"review":true,"reassign":false,
                     "parallelism":2,"rounds":3,
                     "members":[{"id":"reviewer","name":"审核","role":"复核结论","deploymentId":""}]}
                    """);
            var create = node(Map.of("name", "操场创建", "kind", "multi",
                    "templateKey", "supervisor", "systemPrompt", "受控数据", "deploymentId", model,
                    "execution", policy.deepCopy().set("resources",
                            node(Map.of("skill", List.of(skill), "mcp", List.of(mcp))))));
            String apps = "/agent-applications";
            var created = client.ok(client.call("POST", apps, create, true, "playground-policy"));
            assertEquals(created, client.ok(client.call("POST", apps, create, true, "playground-policy")));
            String first = created.at("/application/id").asText();
            var detail = client.ok(client.call("GET", apps + "/" + first, null));
            assertEquals(created.at("/draft/definition"), detail.at("/draft/definition"));
            checkRevision(db, store, p, first, 1);
            var sessions = new BuilderStore(db);
            String session = id(), path = "/agent-builder/sessions/" + session;
            var seed = sessions.begin(p, session, 0, "seed", ConfigurationStore.hash("seed"), "start");
            var draft = node(Map.of("name", "接口验证", "deploymentId", model,
                    "systemPrompt", "受控数据", "skillVersionIds", List.of(skill),
                    "mcpConnectionIds", List.of(mcp), "memoryResourceIds", List.of(),
                    "execution", policy));
            sessions.complete(p, seed, node(Map.of("id",session, "revision",1, "mode","smart",
                    "builderDeploymentId", model, "draft",draft, "turns", List.of(
                            Map.of("input","合成创建指令","reply","合成首轮回复")))), true);
            var save = Map.of("action","save","revision",1);
            var saved = client.ok(client.call("POST",path,save,true,"home-save"));
            assertEquals(saved, client.ok(client.call("POST",path,save,true,"home-save")));
            var sessionView = (ObjectNode) client.ok(client.call("GET",path,null));
            assertEquals(node(Map.of("items", List.of())), sessionView.remove("queue"));
            assertEquals(saved, sessionView);
            String home = saved.at("/application/application/id").asText();
            assertNotEquals(first,home);
            checkRevision(db, store, p, home, 1);
            compileFrozen(db, resources, p, store.get(p, home, 1L));
            var publication = new AgentPublications(store, resources, (owner, frozen) -> {
                assertEquals(6, frozen.at("/definition/execution/steps").asInt());
                return AgentPublicationsTest.receipt(frozen);
            });
            var release = publication.publish(actor, home,
                    node(Map.of("expectedRevision",1,"expectedDeploymentRevision",0)), "publish-home");
            var edited = (ObjectNode) draft.deepCopy();
            ((ObjectNode) edited.get("execution")).put("steps",9);
            var latest = client.ok(client.call("POST", path,
                    Map.of("action","save","revision",2,"draft",edited),true,"home-change"));
            assertEquals(home,latest.at("/application/application/id").asText());
            assertEquals(2,latest.at("/application/draft/revision").asInt());
            assertEquals(409,client.call("POST",path,save,true,"stale-home").statusCode());
            var reopened = new ConfigurationStore(db.source, db.schema);
            assertEquals(9,reopened.get(p,home,null).at("/definition/execution/steps").asInt());
            checkRevision(db,reopened,p,home,1);
            var pointer = db.read(c -> publication.release(c,actor,release.at("/release/id").asText()));
            assertEquals(1,number(pointer,"configuration_revision"));
            for (var other : List.of(new WorkspacePrincipal(id(),p.workspaceId(),p.userId()),
                    new WorkspacePrincipal(p.tenantId(),id(),p.userId()),
                    new WorkspacePrincipal(p.tenantId(),p.workspaceId(),id()))) {
                assertEquals(404,assertThrows(ConfigurationStore.Failure.class,
                        () -> reopened.get(other,home,null)).status);
                assertEquals(404,assertThrows(ConfigurationStore.Failure.class,
                        () -> sessions.get(other,session)).status);
            }
            if (browser) {
                String dialog = id();
                var opening = sessions.begin(p, dialog, 0, "web-seed", ConfigurationStore.hash("web-seed"), "start");
                sessions.complete(p, opening, node(Map.of("id",dialog, "revision",1, "mode","smart",
                        "builderDeploymentId",model, "turns", List.of(Map.of("input","创建计划助手",
                        "reply","合成首轮回复","state","applied","summary",List.of())),
                        "draft",Map.of("name","对话创建","deploymentId",model,"systemPrompt","核实可用证据",
                        "skillVersionIds",List.of(),"mcpConnectionIds",List.of(),"memoryResourceIds",List.of()))),true);
                verifyBrowser(server.port(), phone, password);
                var web = sessions.get(p,dialog);
                assertEquals(23,web.at("/application/draft/definition/execution/steps").asInt());
                var execution = compileBrowserRevision(db, resources, store, p);
                if (controlled != null) {
                    controlled.target(execution.policy().at("/allowTargets/0").asText());
                    StrategyDataPlaneCheck.run(resources,store,execution.compiled(),execution.policy(),endpoint);
                    controlled.verify();
                }
                db.read(c -> {
                    var counts = one(c, "SELECT COUNT(*) AS n,COUNT(DISTINCT agent_id) AS agents"
                            + " FROM studio_agent_strategy WHERE tenant_id=? AND space_id=?"
                            + " AND max_steps IN (23,27) AND collaboration_mode='teams'"
                            + " AND is_progress_shared=1",p.tenantId(),p.workspaceId());
                    assertEquals(3,number(counts,"n"));
                    assertEquals(2,number(counts,"agents"));
                    return null;
                });
            }
        }
    }

    record FrozenBrowserTeam(JsonNode compiled, JsonNode policy) {}

    /** Read the actual edited revision back through SQL, then resolve the exact SPI policy.
     * Optional test hand-off contains no user, credentials, prompts, or model endpoint. */
    static FrozenBrowserTeam compileBrowserRevision(Jdbc db, Resources resources, ConfigurationStore store,
            WorkspacePrincipal p) throws Exception {
        var edited = db.read(c -> rows(c,
                "SELECT c.agent_id,c.revision FROM studio_agent_config c JOIN studio_agent_strategy s"
                + " USING(tenant_id,space_id,agent_id,revision)"
                + " WHERE c.tenant_id=? AND c.space_id=? AND c.created_by=? AND s.max_steps=27"
                + " AND s.collaboration_mode='teams'",p.tenantId(),p.workspaceId(),p.userId()));
        assertEquals(1, edited.size());
        String app = text(edited.get(0), "agent_id");
        assertEquals(2, number(edited.get(0), "revision"));
        assertEquals(23, store.get(p,app,1L).at("/definition/execution/steps").asInt());
        var saved = store.get(p,app,2L);
        var compiler = new DefinitionCompiler(node(Map.of("vaultIds",List.of())), resources)
                .fixedTeams(true).executionStrategies(true);
        var compiled = compiler.compile(p, saved);
        String fingerprint = compiled.path("model").asText().substring("studio:".length());
        var policy = ConfigurationStore.JSON.readTree(
                new CompiledSnapshots(db,resources).model(fingerprint)).path("studioExecution");
        assertEquals(27, policy.path("steps").asInt());
        assertTrue(policy.path("shareProgress").asBoolean());
        assertEquals(saved.at("/definition/entryMemberKey"),policy.path("entryMemberKey"));
        assertEquals(saved.at("/definition/members/0/allowTargets"),policy.path("allowTargets"));
        assertEquals(1, policy.path("allowTargets").size());
        String output = System.getenv("STUDIO_FIXTURE_POLICY_OUTPUT");
        if (output != null) java.nio.file.Files.writeString(Path.of(output),policy.toString(),
                java.nio.file.StandardOpenOption.CREATE_NEW);
        return new FrozenBrowserTeam(compiled, policy);
    }

    /** Only the synthetic login goes to Playwright. Never forward the fixture's SQL credentials. */
    private static void verifyBrowser(int port, String phone, String password) throws Exception {
        Path web = Path.of(System.getenv("STUDIO_FIXTURE_WEB")).toRealPath();
        var launch = new ProcessBuilder("node", "tests/browser/mysql-creation-flow.mjs")
                .directory(web.toFile()).inheritIO();
        var env = launch.environment();
        env.keySet().retainAll(Set.of("PATH", "HOME", "TMPDIR", "LANG", "PLAYWRIGHT_BROWSERS_PATH","STUDIO_BROWSER_EXECUTABLE"));
        env.put("STUDIO_FLOW_API", "http://127.0.0.1:" + port);
        env.put("STUDIO_FLOW_PHONE", phone);
        env.put("STUDIO_FLOW_PASSWORD", password);
        var child = launch.start();
        try {
            assertTrue(child.waitFor(300, TimeUnit.SECONDS), "Browser flow timed out");
            assertEquals(0, child.exitValue(), "Browser fixture failed");
        } finally {
            if (child.isAlive()) child.destroy();
        }
    }

    private static void compileFrozen(Jdbc db, Resources resources, WorkspacePrincipal owner,
            JsonNode saved) throws Exception {
        var catalog = node(Map.of("vaultIds",List.of()));
        var compiler = new DefinitionCompiler(catalog, resources).fixedTeams(true);
        assertEquals("EXECUTION_STRATEGY_RUNTIME_NOT_ENABLED",
                assertThrows(ConfigurationStore.Failure.class, () -> compiler.compile(owner,saved))
                        .getMessage());
        compiler.executionStrategies(true).mcpResolver((principal, agent, resource) -> {
            assertEquals(owner, principal);
            assertEquals(saved.path("id").asText(),agent);
            assertEquals("lookup_order",resource.at("/manifest/allowedTools/0").asText());
            return node(Map.of("url",MCP,"tools",List.of("lookup_order")));
        });
        JsonNode compiled = compiler.compile(owner,saved);
        var team = ConfigurationStore.JSON.readTree(compiled.path("definitionFiles")
                .path(CompiledTeamDefinition.FILE).asText());
        assertEquals("member_reviewer",team.path("entryMemberKey").asText());
        assertEquals("1",team.at("/members/1/definition/skills/0/version").asText());
        assertEquals("lookup_order",team.at("/members/1/definition/mcpServers/0/enableTools/0").asText());
        String fingerprint = compiled.path("model").asText().substring("studio:".length());
        var pin = ConfigurationStore.JSON.readTree(new CompiledSnapshots(db,resources).model(fingerprint));
        assertEquals("plan",pin.at("/studioExecution/mode").asText());
        assertEquals("main",pin.at("/studioExecution/allowTargets/0").asText());
        assertEquals(0,pin.at("/studioExecution/maxTokens").asInt(-1));
        assertEquals(compiled, new DefinitionCompiler(catalog, resources).fixedTeams(true)
                .executionStrategies(true).compile(owner,saved));
    }

    private static void checkRevision(Jdbc db, ConfigurationStore store, WorkspacePrincipal owner,
            String agent, long revision) throws Exception {
        var definition = store.get(owner,agent,revision).path("definition");
        assertEquals("member_reviewer",definition.path("entryMemberKey").asText());
        assertEquals("main",definition.at("/members/0/allowTargets/0").asText());
        assertEquals(6,definition.at("/execution/steps").asInt());
        assertFalse(definition.at("/execution/showProgress").asBoolean(true));
        assertTrue(definition.at("/execution/shareProgress").asBoolean());
        assertEquals(0,definition.at("/limits/maxTokens").asInt(-1));
        assertEquals(80000,definition.at("/limits/timeoutMs").asInt());
        assertEquals(1,definition.at("/members/1/skills").size());
        assertEquals(1,definition.at("/members/1/mcpBindings").size());
        db.read(c -> {
            var row = one(c, "SELECT id,max_steps,is_progress_shared,is_progress_visible"
                    + " FROM studio_agent_strategy WHERE tenant_id=? AND space_id=? AND agent_id=? AND revision=?",
                    owner.tenantId(),owner.workspaceId(),agent,revision);
            assertTrue(number(row,"id") > 0);
            assertEquals(6,number(row,"max_steps"));
            assertTrue(yes(row,"is_progress_shared"));
            assertFalse(yes(row,"is_progress_visible"));
            return null;
        });
    }
}
