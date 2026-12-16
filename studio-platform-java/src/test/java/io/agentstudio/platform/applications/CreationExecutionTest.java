package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.CompiledTeamDefinition;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

class CreationExecutionTest {
    final AgentApplicationsApiTest fixture = new AgentApplicationsApiTest();
    String model;
    JsonNode connection;

    @BeforeEach
    void prepare() throws Exception {
        fixture.setup();
        connection =
                node(
                        fixture.resources.customConnection(
                                fixture.actor,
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
                                                "fixture"))));
        model = deploy("model");
    }

    private String deploy(String name) throws Exception {
        return fixture.resources
                        .deployment(
                                fixture.actor,
                                null,
                                node(
                                        Map.of(
                                                "name",
                                                name,
                                                "model",
                                                "local-" + name,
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
                                                Map.of("temperature", 0))))
                        .path("id")
                        .asText();
    }

    private ObjectNode creation() {
        var creation =
                JSON.createObjectNode()
                        .put("name", "测试应用")
                        .put("kind", "multi")
                        .put("templateKey", "supervisor")
                        .put("systemPrompt", "起草")
                        .put("deploymentId", model);
        var execution =
                creation.putObject("execution")
                        .put("mode", "plan")
                        .put("collaboration", "teams")
                        .put("leader", "audit")
                        .put("steps", "")
                        .put("maxIterations", 11)
                        .put("timeoutSeconds", 20)
                        .put("replans", 0)
                        .put("maxTokens", 0)
                        .put("shareProgress", false);
        execution
                .putArray("members")
                .addObject()
                .put("name", "校对")
                .put("role", "核实证据")
                .put("id", "audit")
                .put("deploymentId", "");
        return creation;
    }

    private ObjectNode supervisor() {
        var body = creation();
        var execution = (ObjectNode) body.get("execution");
        execution.put("collaboration", "supervisor").put("leader", "");
        execution.withArray("members").addObject()
                .put("id", "delivery")
                .put("name", "配送")
                .put("role", "查询物流")
                .put("deploymentId", model);
        return body;
    }

    @Test
    void supervisorCreatesAndCompilesOnlyDirectChildrenAndKeepsNarrowedGrants() throws Exception {
        var actor = fixture.actor;
        var body = supervisor();
        var alternate = deploy("alternate");
        ((ObjectNode) body.at("/execution/members/1")).put("deploymentId", alternate);
        var created = fixture.api.create(actor, body, "two-children");
        String id = created.at("/application/id").asText();
        var saved = fixture.store.get(actor.principal(), id, 1L);
        var definition = saved.get("definition");
        assertEquals("main", definition.path("entryMemberKey").asText());
        assertEquals(node(List.of("member_audit", "member_delivery")),
                definition.at("/members/0/allowTargets"));
        assertEquals("核实证据", definition.at("/members/1/systemPrompt").asText());
        assertEquals("查询物流", definition.at("/members/2/systemPrompt").asText());
        assertEquals(model, definition.at("/members/1/model/id").asText());
        assertEquals(alternate, definition.at("/members/2/model/id").asText());
        var compiler = new DefinitionCompiler(node(Map.of("vaultIds", List.of())), fixture.resources)
                .fixedTeams(true).executionStrategies(true);
        var compiled = compiler.compile(actor.principal(), saved);
        var team = JSON.readTree(compiled.path("definitionFiles").get(CompiledTeamDefinition.FILE).asText());
        assertEquals(3, team.get("members").size());
        assertEquals(definition.at("/members/0/allowTargets"), team.at("/members/0/allowTargets"));
        for (int i : List.of(1, 2)) {
            var child = team.path("members").get(i);
            assertTrue(child.get("allowTargets").isEmpty());
            assertTrue(child.at("/definition/mcpServers").isEmpty());
            for (var config : child.at("/definition/tools/0/configs"))
                if ("agent_spawn".equals(config.path("name").asText()))
                    assertFalse(config.get("enabled").asBoolean());
        }
        var draft = (ObjectNode) created.at("/draft/definition");
        ((ObjectNode) draft.at("/members/0")).putArray("allowTargets").add("member_audit");
        ((ObjectNode) draft.get("execution")).put("mode", "react");
        var edited = fixture.api.save(actor, id, 1, node(Map.of("definition", draft)));
        assertEquals(node(List.of("member_audit")), edited.at("/draft/definition/members/0/allowTargets"));
    }

    @Test
    void supervisorHonorsTheFifteenChildLimitAndRejectsDuplicateIdentities() throws Exception {
        var body = supervisor();
        var members = ((ObjectNode) body.get("execution")).withArray("members");
        for (int i = members.size(); i < 15; i++) {
            members.add(((ObjectNode) members.get(0)).deepCopy()
                    .put("id", "child" + i).put("name", "成员" + i));
        }
        var created = fixture.api.create(fixture.actor, body, "max-children");
        assertEquals(16, created.at("/draft/definition/members").size());
        assertEquals(15, created.at("/draft/definition/members/0/allowTargets").size());
        members.add(((ObjectNode) members.get(0)).deepCopy().put("id", "extra").put("name", "额外"));
        assertThrows(Failure.class, () -> fixture.api.create(fixture.actor, body, "too-many"));
        members.remove(15);
        var last = (ObjectNode) members.get(14);
        last.put("id", "audit");
        assertEquals("INVALID_MEMBER_KEY", assertThrows(Failure.class,
                () -> fixture.api.create(fixture.actor, body, "duplicate-id")).getMessage());
        last.put("id", "last").put("name", "校对");
        assertEquals("DUPLICATE_MEMBER_NAME", assertThrows(Failure.class,
                () -> fixture.api.create(fixture.actor, body, "duplicate-name")).getMessage());
        assertEquals(1, node(fixture.api.list(fixture.actor, Map.of())).get("items").size());
    }

    @Test
    void supervisorAllowsEmptyLegacyCreationButNeverAnAlternateLeaderOrHiddenMembers()
            throws Exception {
        var body = supervisor();
        var execution = (ObjectNode) body.get("execution");
        execution.put("leader", "audit");
        assertThrows(Failure.class, () -> fixture.api.create(fixture.actor, body, "child-leader"));
        execution.put("leader", "").put("collaboration", "single");
        body.put("kind", "single").put("templateKey", "single");
        assertThrows(Failure.class, () -> fixture.api.create(fixture.actor, body, "hidden-members"));
        body.put("kind", "multi").put("templateKey", "supervisor");
        execution.put("collaboration", "supervisor").putArray("members");
        var empty = fixture.api.create(fixture.actor, body, "empty-supervisor");
        assertEquals(1, empty.at("/draft/definition/members").size());
        assertTrue(empty.at("/draft/definition/members/0/allowTargets").isEmpty());
    }

    @Test
    void changingTeamLeaderDoesNotTransferOldTargetsOrMakeTheNewLeaderASupervisor()
            throws Exception {
        var body = supervisor();
        var execution = (ObjectNode) body.get("execution");
        execution.put("collaboration", "teams");
        var previous = fixture.api.definitions.initial(body);
        execution.put("leader", "audit");
        var next = fixture.api.definitions.initial(body);
        CreationExecution.retainDelegations(next, previous);
        assertEquals("member_audit", next.at("/members/0/key").asText());
        assertTrue(next.at("/members/0/allowTargets").isEmpty());
        var raw = fixture.api.definitions.canonical(
                fixture.actor, "测试应用", "", next, UUID.randomUUID().toString());
        ((ObjectNode) raw.get("execution")).put("collaboration", "supervisor");
        for (String leader : List.of("audit", "")) {
            ((ObjectNode) raw.get("execution")).put("leader", leader);
            assertEquals("STRATEGY_MEMBERS_MISMATCH", assertThrows(Failure.class,
                    () -> fixture.store.save(fixture.actor.principal(), null, null, "forged", raw))
                    .getMessage());
        }
    }

    @Test
    void builderAddsChildrenToSavedSingleWithoutTransferringGrantsOnStrategyChanges()
            throws Exception {
        var actor = fixture.actor;
        String id = UUID.randomUUID().toString();
        var state = AgentBuilderApi.start(id, node(Map.of("builderDeploymentId", model, "mode", "smart")));
        state.put("revision", 1);
        var draft = (ObjectNode) state.get("draft");
        draft.put("name", "订单助手").put("deploymentId", model).put("systemPrompt", "分派并汇总");
        var store = new BuilderStore(fixture.db);
        var lease = store.begin(actor.principal(), id, 0, "start", ConfigurationStore.hash("start"), "start");
        store.complete(actor.principal(), lease, state, false);
        var builder = new AgentBuilderApi(fixture.api, null);
        var first = builder.command(actor, id, "save1", node(Map.of("action", "save", "revision", 1)));
        String app = first.at("/application/application/id").asText();
        var execution = (ObjectNode) supervisor().get("execution");
        var skill = orderSkill();
        var reviewer = (ObjectNode) execution.at("/members/0");
        reviewer.putArray("skillVersionIds").add(skill.get("versionId"));
        draft.set("execution", execution);
        var edit = node(Map.of("action", "edit", "revision", 2, "draft", draft));
        var edited = builder.command(actor, id, "edit", edit);
        assertEquals(2, edited.at("/draft/execution/members").size());
        var saved = builder.command(actor, id, "save2", node(Map.of("action", "save", "revision", 3)));
        assertEquals(app, saved.at("/application/application/id").asText());
        assertEquals(2, saved.at("/application/draft/revision").asInt());
        assertEquals(node(List.of("member_audit", "member_delivery")),
                saved.at("/application/draft/definition/members/0/allowTargets"));
        assertEquals(skill.get("id"), fixture.store.get(actor.principal(), app, 2L)
                .at("/definition/members/1/skills/0/id"));
        reviewer.remove("skillVersionIds");
        execution.put("collaboration", "teams");
        var change = node(Map.of("action", "save", "revision", 4, "draft", draft));
        var switched = builder.command(actor, id, "save3", change);
        assertEquals("main", switched.at("/application/draft/definition/members/0/key").asText());
        assertTrue(switched.at("/application/draft/definition/members/0/allowTargets").isEmpty());
        assertEquals(skill.get("versionId"), switched.at("/draft/execution/members/0/skillVersionIds/0"));
        reviewer.putArray("skillVersionIds");
        execution.put("collaboration", "supervisor").put("leader", "");
        builder.command(actor, id, "save4", node(Map.of("action", "save", "revision", 5, "draft", draft)));
        assertTrue(fixture.store.get(actor.principal(), app, 4L)
                .at("/definition/members/0/allowTargets").isEmpty());
        assertTrue(fixture.store.get(actor.principal(), app, 4L)
                .at("/definition/members/1/skills").isEmpty());
        draft.put("name", "新名称");
        builder.command(actor, id, "save5", node(Map.of("action", "save", "revision", 6, "draft", draft)));
        assertTrue(fixture.store.get(actor.principal(), app, 5L)
                .at("/definition/members/0/allowTargets").isEmpty());
    }

    @Test
    void playgroundPinsLeaderLimitsAndResourcesAcrossEditsAndLegacyClients() throws Exception {
        var actor = fixture.actor;
        var body = creation();
        var skill =
                fixture.resources.agentResource(
                        actor,
                        node(
                                Map.of(
                                        "name",
                                        "合成技能",
                                        "type",
                                        "skill",
                                        "manifest",
                                        Map.of(
                                                "name",
                                                "check",
                                                "instructions",
                                                "校对语法",
                                                "executionMode",
                                                "instruction_only",
                                                "scriptsDeclared",
                                                false))));
        ((ObjectNode) body.get("execution"))
                .putObject("resources")
                .putArray("skill")
                .add(skill.get("versionId"));
        var created = fixture.api.create(actor, body, "playground-create");
        assertEquals(created, fixture.api.create(actor, body, "playground-create"));
        String id = created.at("/application/id").asText();
        var saved = fixture.store.get(actor.principal(), id, 1L);
        var definition = saved.get("definition");
        assertEquals("member_audit", definition.get("entryMemberKey").asText());
        assertEquals("核实证据", definition.at("/members/0/systemPrompt").asText());
        assertEquals(node(List.of("main")), definition.at("/members/0/allowTargets"));
        assertTrue(definition.at("/members/1/allowTargets").isEmpty());
        assertEquals(model, definition.at("/members/0/model/id").asText());
        assertEquals(skill.get("id"), definition.at("/members/1/skills/0/id"));
        assertFalse(definition.get("execution").has("resources"));
        assertFalse(definition.get("execution").has("members"));
        assertEquals(11, definition.at("/limits/maxIterations").asInt());
        assertEquals(20000, definition.at("/limits/timeoutMs").asInt());
        assertEquals(0, definition.at("/limits/maxTokens").asInt(-1));
        assertEquals(0, definition.at("/execution/replans").asInt(-1));
        assertFalse(definition.at("/execution/shareProgress").asBoolean(true));
        assertEquals("", definition.at("/execution/steps").asText());
        var legacy = (ObjectNode) created.at("/draft/definition").deepCopy();
        assertEquals(definition.get("execution"), legacy.remove("execution"));
        var patched =
                fixture.api.save(
                        actor, id, 1, node(Map.of("definition", legacy, "applicationName", "更名")));
        assertEquals(definition.get("execution"), patched.at("/draft/definition/execution"));
        var edit = (ObjectNode) patched.at("/draft/definition");
        ((ObjectNode) edit.get("execution")).put("mode", "react");
        fixture.api.save(actor, id, 2, node(Map.of("definition", edit)));
        assertEquals(
                "plan",
                fixture.store
                        .get(actor.principal(), id, 1L)
                        .at("/definition/execution/mode")
                        .asText());
        assertEquals(
                "react",
                fixture.store
                        .get(actor.principal(), id, 3L)
                        .at("/definition/execution/mode")
                        .asText());
    }

    @Test
    void invalidSettingsAndHiddenDelegationNeverCreateAgents() throws Exception {
        var actor = fixture.actor;
        for (String invalid :
                List.of(
                        "{\"leader\":\"ghost\"}",
                        "{\"steps\":0}",
                        "{\"rounds\":11}",
                        "{\"maxTokens\":-1}",
                        "{\"maxIterations\":33}",
                        "{\"timeoutSeconds\":301}",
                        "{\"members\":[]}",
                        "{\"collaboration\":\"single\"}",
                        "{\"resources\":{\"skill\":[\"invalid\"]}}",
                        "{\"foo\":true}")) {
            var body = creation();
            ((ObjectNode) body.get("execution")).setAll((ObjectNode) JSON.readTree(invalid));
            var error =
                    assertThrows(Failure.class, () -> fixture.api.create(actor, body, "invalid"));
            assertEquals(400, error.status, invalid);
        }
        assertTrue(node(fixture.api.list(actor, Map.of())).path("items").isEmpty());
    }

    private JsonNode orderSkill() throws Exception {
        return fixture.resources.agentResource(fixture.actor, node(Map.of(
                "type", "skill", "name", "订单校对规范",
                "manifest", Map.of("name", "review_order", "description", "核实订单字段",
                        "executionMode", "instruction_only", "scriptsDeclared", false,
                        "instructions", "仅供运行时使用的正文"))));
    }

    @Test
    void revalidatesChildResourcesBeforeApprovalAndLeavesTheProposalPending() throws Exception {
        var actor = fixture.actor;
        var skill = orderSkill();
        var catalog = BuilderCatalog.load(fixture.resources, actor);
        String id = UUID.randomUUID().toString();
        var state = AgentBuilderApi.start(id,
                node(Map.of("builderDeploymentId", model, "mode", "smart")));
        state.put("revision", 1);
        var execution = creation().get("execution");
        ((ObjectNode) execution.at("/members/0")).putArray("skillVersionIds")
                .add(catalog.alias("skill", skill.path("versionId").asText()));
        BuilderProposal.propose(state, catalog, "给校对员挂技能",
                new BuilderRuntime.Result(node(Map.of("reply", "请确认",
                        "changes", Map.of("execution", execution))).toString(), "session", "run"));
        var store = new BuilderStore(fixture.db);
        var lease = store.begin(actor.principal(), id, 0, "first", ConfigurationStore.hash(id), "start");
        store.complete(actor.principal(), lease, state, false);
        fixture.resources.delete(actor, "agent-resource", skill.get("id").asText());
        var builder = new AgentBuilderApi(fixture.api, null);
        var command = node(Map.of("action", "approve", "revision", 1));
        assertEquals("BUILDER_RESOURCE_UNAVAILABLE", assertThrows(Failure.class,
                () -> builder.command(actor, id, "approve", command)).getMessage());
        var after = store.get(actor.principal(), id);
        assertTrue(after.has("pending"));
        assertTrue(after.at("/draft/execution/members").isEmpty());
        assertEquals(1, after.path("revision").asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"teams", "supervisor"})
    void builderProposalApprovalSaveReplayAndConflictingPlaygroundEdit(String collaboration)
            throws Exception {
        var actor = fixture.actor;
        var skill = orderSkill();
        var mcp = fixture.resources.agentResource(actor, node(Map.of(
                "type", "mcp", "name", "配送查询",
                "manifest", Map.of("url", "http://127.0.0.1:18106/mcp", "transport", "streamable-http",
                        "readOnly", true, "allowedTools", List.of("lookup_delivery")))));
        var catalog = BuilderCatalog.load(fixture.resources, actor);
        String id = UUID.randomUUID().toString();
        var state =
                AgentBuilderApi.start(
                        id, node(Map.of("builderDeploymentId", model, "mode", "smart")));
        state.put("revision", 1);
        String alias = catalog.alias("model", model);
        boolean teams = collaboration.equals("teams");
        var proposal = teams ? creation() : supervisor();
        proposal.remove(List.of("kind", "templateKey"));
        proposal.put("deploymentId", alias);
        for (var child : proposal.at("/execution/members"))
            ((ObjectNode) child).put("deploymentId", alias);
        String skillRef = catalog.alias("skill", skill.get("versionId").asText());
        String mcpRef = catalog.alias("mcp", mcp.get("versionId").asText());
        ((ObjectNode) proposal.at("/execution/members/0")).putArray("skillVersionIds").add(skillRef);
        int delivery = teams ? 0 : 1;
        ((ObjectNode) proposal.at("/execution/members/" + delivery)).putArray("mcpConnectionIds").add(mcpRef);
        var result =
                new BuilderRuntime.Result(
                        node(Map.of("reply", "建议", "changes", proposal)).toString(),
                        "session",
                        "run");
        BuilderProposal.propose(state, catalog, "生成方案", result);
        assertEquals("react", state.at("/draft/execution/mode").asText());
        assertEquals("plan", state.at("/pending/execution/mode").asText());
        assertEquals(model, state.at("/pending/execution/members/0/deploymentId").asText());
        var summary = state.at("/turns/0/summary").toString();
        assertTrue(summary.contains("校对 · 技能 → 订单校对规范"));
        assertTrue(summary.contains((teams ? "校对" : "配送") + " · MCP 工具 → 配送查询"));
        assertTrue(state.at("/draft/execution/members").isEmpty());
        var store = new BuilderStore(fixture.db);
        var lease =
                store.begin(
                        actor.principal(),
                        id,
                        0,
                        "first",
                        ConfigurationStore.hash("first"),
                        "start");
        store.complete(actor.principal(), lease, state, false);
        var builder = new AgentBuilderApi(fixture.api, null);
        var approved =
                builder.command(
                        actor, id, "approve", node(Map.of("action", "approve", "revision", 1)));
        var context = BuilderProposal.context((ObjectNode) approved, catalog, "继续");
        for (var secret : List.of(model, skill.get("versionId").asText(), mcp.get("versionId").asText(),
                "仅供运行时使用的正文", "127.0.0.1")) assertFalse(context.contains(secret));
        var plan = JSON.readTree(context).at("/draft/execution/members");
        assertEquals(skillRef, plan.at("/0/skillVersionIds/0").asText());
        assertEquals(mcpRef, plan.at("/" + delivery + "/mcpConnectionIds/0").asText());
        assertEquals(model, approved.at("/draft/execution/members/0/deploymentId").asText());
        var save = node(Map.of("action", "save", "revision", 2));
        var saved = builder.command(actor, id, "save", save);
        // JDBC reloads small revision values as IntNode. Compare actual JSON wire values.
        var replay = builder.command(actor, id, "save", save);
        assertEquals(JSON.readTree(JSON.writeValueAsBytes(saved)), replay);
        var read = store.get(actor.principal(), id);
        var appId = read.at("/application/application/id").asText();
        var revision = fixture.store.get(actor.principal(), appId, 1L);
        var pins = revision.at("/definition/members");
        var reopened = fixture.api.detail(actor, revision).at("/draft/definition/members");
        int auditIndex = teams ? 0 : 1, deliveryIndex = teams ? 0 : 2, mainIndex = teams ? 1 : 0;
        assertEquals(skill.get("id"), pins.get(auditIndex).at("/skills/0/id"));
        assertEquals(mcp.get("id"), pins.get(deliveryIndex).at("/mcpBindings/0/id"));
        assertEquals(skill.get("versionId"), reopened.get(auditIndex).at("/skillVersionIds/0"));
        assertEquals(mcp.get("versionId"), reopened.get(deliveryIndex).at("/mcpConnectionIds/0"));
        assertTrue(reopened.get(mainIndex).path("skillVersionIds").isEmpty());
        assertTrue(reopened.get(mainIndex).path("mcpConnectionIds").isEmpty());
        if (!teams) {
            assertTrue(reopened.get(auditIndex).path("mcpConnectionIds").isEmpty());
            assertTrue(reopened.get(deliveryIndex).path("skillVersionIds").isEmpty());
        }
        assertEquals(teams ? "member_audit" : "main", revision.at("/definition/entryMemberKey").asText());
        assertEquals(collaboration, revision.at("/definition/execution/collaboration").asText());
        assertEquals(
                node(teams ? List.of("main") : List.of("member_audit", "member_delivery")),
                revision.at("/definition/members/0/allowTargets"));
        assertEquals(
                read.at("/application/draft/definition/execution"),
                revision.at("/definition/execution"));
        assertEquals(read.get("draft"), read.get("saved"));
        var edit =
                node(
                        Map.of(
                                "definition",
                                read.at("/application/draft/definition"),
                                "applicationName",
                                "操场修改"));
        fixture.api.save(actor, appId, 1, edit);
        var stale = (ObjectNode) read.get("draft").deepCopy();
        stale.put("name", "过时名称");
        var retry = node(Map.of("action", "save", "revision", 3, "draft", stale));
        assertEquals(
                "REVISION_CONFLICT",
                assertThrows(Failure.class, () -> builder.command(actor, id, "save2", retry))
                        .getMessage());
        assertEquals(
                "操场修改",
                fixture.store.get(actor.principal(), appId, null).at("/definition/name").asText());
        assertEquals(read, store.get(actor.principal(), id));
    }
}
