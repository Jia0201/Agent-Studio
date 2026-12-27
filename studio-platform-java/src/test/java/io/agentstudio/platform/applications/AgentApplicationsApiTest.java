package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.util.*;

public class AgentApplicationsApiTest {
    public Jdbc db;
    public Resources resources;
    public ConfigurationStore store;
    AgentApplicationsApi api;
    public Accounts.Actor actor;

    public @BeforeEach void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        var accounts = new Accounts(db, true);
        var ids = accounts.bootstrap("19900000301", "Controlled-password-only", "配置测试");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "配置测试",
                        "19900000301",
                        "测试空间");
        resources =
                new Resources(
                        db,
                        new byte[32],
                        Set.of("http://127.0.0.1:18107/v1", "http://127.0.0.1:18106/mcp"));
        store = new ConfigurationStore(ds);
        api = new AgentApplicationsApi(store, resources, null);
    }

    @Test
    void minimalCreationSaveNameSyncReplayAndScopeIsolation() throws Exception {
        var body = node(Map.of("name", "初始名称", "kind", "single", "templateKey", "single"));
        var created = api.create(actor, body, "create-basic");
        assertEquals(created, api.create(actor, body, "create-basic"));
        String id = created.at("/application/id").asText();
        assertEquals("", created.at("/application/goal").asText());
        assertTrue(created.at("/draft/definition/members/0/deploymentId").isNull());
        assertTrue(created.at("/application/latestVersion").isNull());
        var definition = (ObjectNode) created.at("/draft/definition").deepCopy();
        ((ObjectNode) definition.path("members").get(0))
                .put("name", "新的成员名称")
                .set("icon", node(Map.of("kind", "builtin", "name", "headset")));
        var patch = node(Map.of("definition", definition));
        var saved = api.save(actor, id, 1, patch);
        assertEquals("新的成员名称", saved.at("/application/name").asText());
        assertEquals("headset", saved.at("/application/icon/name").asText());
        assertEquals(saved, api.save(actor, id, 1, patch));
        assertEquals(2, saved.at("/draft/revision").asInt());
        assertEquals("初始名称", store.get(actor.principal(), id, 1L).at("/definition/name").asText());
        var foreign =
                new Accounts.Actor(
                        UUID.randomUUID().toString(),
                        actor.spaceId(),
                        actor.tenantId(),
                        "member",
                        "member",
                        false,
                        "",
                        "other",
                        "19900000302",
                        actor.workspaceName());
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> store.get(foreign.principal(), id, null))
                        .status);
        assertTrue(node(api.list(foreign, Map.of())).path("items").isEmpty());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.create(
                                                actor,
                                                node(
                                                        Map.of(
                                                                "name",
                                                                "changed",
                                                                "kind",
                                                                "single",
                                                                "templateKey",
                                                                "single")),
                                                "create-basic"))
                        .status);
    }

    @Test
    void newApplicationsDefaultToOnDemandSandboxAndRespectExplicitRestrictions() throws Exception {
        var request = node(Map.of("name", "售后", "kind", "multi", "templateKey", "supervisor"));
        var created = api.create(actor, request, "sandbox-new");
        var defaults = node(Map.of(
                "mode", "auto", "languages", List.of("python", "node", "java", "shell"),
                "skills", true, "read", true, "write", true, "workspace", true));
        assertEquals(defaults, created.at("/draft/definition/sandbox"));
        var draft = (ObjectNode) created.at("/draft/definition").deepCopy();
        draft.remove("sandbox");
        var input = node(Map.of("name", "售后", "definition", draft));
        var fromDraft = api.create(actor, input, "sandbox-draft");
        assertEquals(defaults, fromDraft.at("/draft/definition/sandbox"));
        assertFalse(input.path("definition").has("sandbox"));
        assertEquals(fromDraft, api.create(actor, input, "sandbox-draft"));

        var disabled = node(Map.of(
                "mode", "disabled", "languages", List.of(),
                "skills", false, "read", false, "write", false, "workspace", false));
        draft.set("sandbox", disabled);
        var restricted = api.create(actor, node(Map.of("name", "售后", "definition", draft)), "sandbox-off");
        assertEquals(disabled, restricted.at("/draft/definition/sandbox"));
        String id = created.at("/application/id").asText();
        var saved = api.save(actor, id, 1, node(Map.of("definition", draft)));
        assertEquals(disabled, saved.at("/draft/definition/sandbox"));
        draft.remove("sandbox");
        api.save(actor, id, 2, node(Map.of("definition", draft, "applicationName", "售后服务")));
        assertEquals(disabled, store.get(actor.principal(), id, null).at("/definition/sandbox"));
        draft.putNull("sandbox");
        assertEquals(400, assertThrows(ConfigurationStore.Failure.class,
                () -> api.save(actor, id, 3, node(Map.of("definition", draft)))).status);
        assertEquals(disabled, store.get(actor.principal(), id, null).at("/definition/sandbox"));
    }

    @Test
    void historicalDefinitionsWithoutSandboxStayUnchangedOnReadAndConversion() throws Exception {
        var editor = api.definitions.initial(node(Map.of("name", "旧版", "kind", "multi")));
        var legacy = api.definitions.canonical(actor, "旧版", "", editor, UUID.randomUUID().toString());
        assertFalse(legacy.has("sandbox"));
        var frozen = store.save(actor.principal(), null, null, "before-sandbox", legacy);
        var opened = api.detail(actor, frozen);
        assertFalse(opened.at("/draft/definition").has("sandbox"));
        var id = frozen.path("id").asText();
        api.save(actor, id, 1, node(Map.of("definition", opened.at("/draft/definition"),
                "applicationName", "旧版改名")));
        assertFalse(store.get(actor.principal(), id, 1L).path("definition").has("sandbox"));
        assertFalse(store.get(actor.principal(), id, 2L).path("definition").has("sandbox"));
    }

    @Test
    void entryIconSuppliesMissingTeamIconOnSave() throws Exception {
        var created = api.create(actor, node(Map.of("name", "服务团队", "kind", "multi")), "entry-icon");
        String id = created.at("/application/id").asText();
        ObjectNode draft = created.at("/draft/definition").deepCopy();
        ((ObjectNode) draft.at("/members/0")).putObject("icon").put("kind", "builtin").put("name", "chart");
        api.save(actor, id, 1, node(Map.of("definition", draft)));
        var saved = store.get(actor.principal(), id, null);
        assertEquals("chart", saved.at("/definition/presentation/icon/name").asText());
        var reopened = api.detail(actor, saved);
        assertEquals("chart", reopened.at("/application/icon/name").asText());
        assertEquals(reopened.at("/draft/definition/members/0/icon"), reopened.at("/draft/definition/icon"));
    }

    @Test
    void newApplicationAndMemberIconsSurviveSaveAndReopenIndependently() throws Exception {
        var request = node(Map.of("name", "数据分析", "kind", "multi", "templateKey", "supervisor"));
        var created = api.create(actor, request, "create-icons");
        String id = created.at("/application/id").asText();
        var draft = (ObjectNode) created.at("/draft/definition").deepCopy();
        draft.putObject("icon").put("kind", "builtin").put("name", "chart");
        ((ObjectNode) draft.at("/members/0"))
                .putObject("icon")
                .put("kind", "builtin")
                .put("name", "shield");
        api.save(actor, id, 1, node(Map.of("definition", draft)));

        var reopened = api.detail(actor, store.get(actor.principal(), id, null));
        assertEquals("chart", reopened.at("/application/icon/name").asText());
        assertEquals("chart", reopened.at("/draft/definition/icon/name").asText());
        assertEquals("shield", reopened.at("/draft/definition/members/0/icon/name").asText());
    }

    @Test
    void modelAndSkillMcpPinsAreRealVersionsAndTemperatureZeroSurvives() throws Exception {
        var connection =
                node(
                        resources.customConnection(
                                actor,
                                node(
                                        Map.of(
                                                "name",
                                                "controlled",
                                                "protocol",
                                                "openai",
                                                "baseUrl",
                                                "http://127.0.0.1:18107/v1",
                                                "credentialAlias",
                                                "test",
                                                "apiKey",
                                                "controlled-not-live-secret"))));
        var model =
                resources.deployment(
                        actor,
                        null,
                        node(
                                Map.of(
                                        "name",
                                        "controlled",
                                        "model",
                                        "controlled-model",
                                        "providerId",
                                        connection.path("providerId").asText(),
                                        "credentialId",
                                        connection.path("credentialId").asText(),
                                        "capabilities",
                                        Map.of(
                                                "operations",
                                                List.of("chat"),
                                                "parameters",
                                                List.of("temperature")),
                                        "parameters",
                                        Map.of("temperature", 0))));
        var created =
                api.create(
                        actor,
                        node(
                                Map.of(
                                        "name",
                                        "资源测试",
                                        "kind",
                                        "single",
                                        "templateKey",
                                        "single",
                                        "deploymentId",
                                        model.path("id").asText(),
                                        "systemPrompt",
                                        "独立提示词")),
                        "create-model");
        String id = created.at("/application/id").asText();
        var skill =
                resources.agentResource(
                        actor,
                        node(
                                Map.of(
                                        "type",
                                        "skill",
                                        "name",
                                        "测试Skill",
                                        "manifest",
                                        Map.of(
                                                "name",
                                                "instructions",
                                                "instructions",
                                                "受控说明",
                                                "executionMode",
                                                "instruction_only",
                                                "scriptsDeclared",
                                                false))));
        var mcp =
                resources.agentResource(
                        actor,
                        node(
                                Map.of(
                                        "type",
                                        "mcp",
                                        "name",
                                        "只读测试MCP",
                                        "manifest",
                                        Map.of(
                                                "url",
                                                "http://127.0.0.1:18106/mcp",
                                                "transport",
                                                "streamable-http",
                                                "readOnly",
                                                true,
                                                "allowedTools",
                                                List.of("lookup_order")))));
        var legacy = (ObjectNode) created.at("/draft/definition").deepCopy();
        var member = (ObjectNode) legacy.path("members").get(0);
        member.putArray("skillVersionIds").add(skill.path("versionId").asText());
        member.putArray("mcpConnectionIds").add(mcp.path("versionId").asText());
        member.set(
                "parameterSettings",
                node(Map.of("temperature", Map.of("mode", "custom", "value", 0))));
        var saved = api.save(actor, id, 1, node(Map.of("definition", legacy)));
        var fixed = store.get(actor.principal(), id, 2L);
        assertEquals(0, fixed.at("/definition/members/0/parameters/temperature").asInt(-1));
        assertEquals(
                skill.path("id").asText(), fixed.at("/definition/members/0/skills/0/id").asText());
        assertEquals(
                mcp.path("id").asText(),
                fixed.at("/definition/members/0/mcpBindings/0/id").asText());
        assertEquals("1", fixed.at("/definition/members/0/mcpBindings/0/revision").asText());
        assertEquals(legacy, saved.at("/draft/definition"));
        assertFalse(fixed.toString().contains("controlled-not-live-secret"));
        String version = fixed.at("/definition/presentation/versionId").asText();
        assertEquals("2", api.version(actor, version).path("revision").asText());
        member.putArray("skillVersionIds").add(UUID.randomUUID().toString());
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.save(actor, id, 2, node(Map.of("definition", legacy))))
                        .status);
    }

    @Test
    void cancellationRequiresOfficialConfirmationAndUnknownToolOutcomeIsNotSuccess()
            throws Exception {
        String id = UUID.randomUUID().toString();
        var events =
                node(
                        List.of(
                                Map.of(
                                        "seq",
                                        1,
                                        "type",
                                        "session.run_started",
                                        "payload",
                                        Map.of("run_id", id),
                                        "createdAt",
                                        1000),
                                Map.of(
                                        "seq",
                                        2,
                                        "type",
                                        "session.interrupted",
                                        "payload",
                                        Map.of("status", "interrupted"),
                                        "createdAt",
                                        2000),
                                Map.of(
                                        "seq",
                                        3,
                                        "type",
                                        "session.status_idle",
                                        "payload",
                                        Map.of(),
                                        "createdAt",
                                        2100)));
        var output =
                LegacyExecutionProjection.runs(
                        node(Map.of("id", "session")),
                        node(
                                Map.of(
                                        "id",
                                        "configuration",
                                        "definition",
                                        Map.of("members", List.of()))),
                        events);
        assertEquals("cancelled", output.get(0).path("status").asText());
        assertEquals("tool.operation.completed", LegacyExecutionProjection.toolResultType(""));
        assertEquals(
                "tool.operation.completed", LegacyExecutionProjection.toolResultType("FINISHED"));
        assertEquals("tool.operation.failed", LegacyExecutionProjection.toolResultType("ERROR"));
        assertEquals(
                "tool.operation.succeeded", LegacyExecutionProjection.toolResultType("SUCCESS"));
    }

    @Test
    void officialProjectionKeepsRunsSeparateAndDoesNotTurnAnErrorIntoSuccess() throws Exception {
        String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();
        var events = ConfigurationStore.JSON.createArrayNode();
        events.add(
                node(
                        Map.of(
                                "id",
                                UUID.randomUUID().toString(),
                                "seq",
                                1,
                                "type",
                                "user.message",
                                "payload",
                                Map.of("text", "first"),
                                "createdAt",
                                1000)));
        events.add(
                node(
                        Map.of(
                                "id",
                                UUID.randomUUID().toString(),
                                "seq",
                                2,
                                "type",
                                "session.run_started",
                                "payload",
                                Map.of("run_id", first),
                                "createdAt",
                                1100)));
        events.add(
                node(
                        Map.of(
                                "id",
                                UUID.randomUUID().toString(),
                                "seq",
                                3,
                                "type",
                                "session.error",
                                "payload",
                                Map.of(
                                        "error",
                                        Map.of(
                                                "code",
                                                "model_failed",
                                                "message",
                                                "controlled error")),
                                "createdAt",
                                1200)));
        events.add(
                node(
                        Map.of(
                                "id",
                                UUID.randomUUID().toString(),
                                "seq",
                                4,
                                "type",
                                "session.status_idle",
                                "payload",
                                Map.of(),
                                "createdAt",
                                1300)));
        events.add(
                node(
                        Map.of(
                                "id",
                                UUID.randomUUID().toString(),
                                "seq",
                                5,
                                "type",
                                "user.message",
                                "payload",
                                Map.of("text", "second"),
                                "createdAt",
                                1400)));
        events.add(
                node(
                        Map.of(
                                "id",
                                UUID.randomUUID().toString(),
                                "seq",
                                6,
                                "type",
                                "session.run_started",
                                "payload",
                                Map.of("run_id", second),
                                "createdAt",
                                1500)));
        var result =
                LegacyExecutionProjection.runs(
                        node(Map.of("id", UUID.randomUUID().toString())),
                        node(
                                Map.of(
                                        "id",
                                        UUID.randomUUID().toString(),
                                        "definition",
                                        Map.of("name", "test", "members", List.of()))),
                        events);
        assertEquals(2, result.size());
        assertEquals("failed", result.get(0).path("status").asText());
        assertEquals("running", result.get(1).path("status").asText());
        assertEquals("first", result.get(0).path("input").asText());
        assertEquals("second", result.get(1).path("input").asText());
        assertTrue(result.get(0).path("result").isNull());
        assertEquals(0, LegacyExecutionProjection.forRun(events, "not-a-run").size());
    }
}
