package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

class BuilderCatalogTest {
    private final String model = UUID.randomUUID().toString();
    private final ObjectNode session = AgentBuilderApi.start(
            UUID.randomUUID().toString(), node(Map.of("builderDeploymentId", model, "mode", "smart")));

    private BuilderCatalog catalog(JsonNode... resources) {
        return new BuilderCatalog(Map.of(
                "provider", List.of(node(Map.of("id", "p", "protocol", "openai"))),
                "credential", List.of(node(Map.of("id", "c", "enabled", true, "providerId", "p"))),
                "deployment", List.of(node(Map.of("id", model, "name", "对话模型",
                        "providerId", "p", "credentialId", "c", "config",
                        Map.of("model", "example", "capabilities", Map.of("operations", List.of("chat")))))),
                "agent-resource", List.of(resources)));
    }

    @Test
    void knowledgeUsesAliasesAndRequiresExplicitReviewAndTheSameRevision() throws Exception {
        String id = UUID.randomUUID().toString();
        var bases = JSON.createArrayNode();
        var base = bases.addObject().put("id", id).put("revision", "2").put("name", "售后资料");
        var catalog = catalog().withKnowledge(bases);
        var context = JSON.readTree(BuilderProposal.context(session, catalog, "挂载售后资料"));
        String alias = context.get("catalog").properties().stream()
                .filter(e -> e.getKey().startsWith("knowledge")).findFirst().orElseThrow().getKey();
        assertFalse(context.toString().contains(id));
        suggest(catalog, node(Map.of("knowledgeBindings", List.of(alias))));
        assertEquals(id, session.at("/pending/knowledgeBindings/0/id").asText());
        assertEquals("2", session.at("/pending/knowledgeBindings/0/revision").asText());
        BuilderProposal.decide(session, "approve");
        context = JSON.readTree(BuilderProposal.context(session, catalog, "继续"));
        assertEquals(alias, context.at("/draft/knowledgeBindings/0").asText());
        assertFalse(context.toString().contains(id));
        base.put("revision", "3");
        assertThrows(Failure.class,
                () -> BuilderProposal.context(session, catalog().withKnowledge(bases), "继续"));
    }

    private static ObjectNode resource(String type, String name) {
        return JSON.createObjectNode().put("type", type).put("name", name)
                .put("versionId", UUID.randomUUID().toString()).put("id", UUID.randomUUID().toString());
    }

    private void suggest(BuilderCatalog catalog, JsonNode changes) {
        var result = new BuilderRuntime.Result(
                node(Map.of("reply", "建议", "changes", changes)).toString(), "session", "run");
        BuilderProposal.propose(session, catalog, "修改分工", result);
    }

    private static JsonNode deployment(String id, String name, Map<String, String> chat) {
        return node(Map.of("id", id, "name", name, "providerId", "p", "credentialId", "c",
                "config", Map.of("model", name, "capabilities", Map.of("operations", List.of("chat")),
                        "endpointConfig", Map.of("chat", chat))));
    }

    @Test
    void anthropicDeploymentCanBePickedForAgentScopeButNeverForPiOrAdk() {
        var catalog = new BuilderCatalog(Map.of(
                "provider", List.of(node(Map.of("id", "p", "protocol", "anthropic"))),
                "credential", List.of(node(Map.of("id", "c", "enabled", true, "providerId", "p"))),
                "deployment", List.of(deployment(model, "controlled", Map.of()))));
        assertEquals(node(List.of("agentscope")), catalog.models.at("/0/runtimes"));
        assertEquals(model, catalog.availableModel(model, node(Map.of("runtime", "agentscope"))));
        for (var runtime : List.of("pi", "google-adk"))
            assertNull(catalog.availableModel(model, node(Map.of("runtime", runtime))));
        assertFalse(catalog.usesResponses(model));
    }

    private BuilderCatalog runtimeCatalog(String compatible) {
        // The provider defaults to Responses. An explicit per-deployment override takes priority.
        return new BuilderCatalog(Map.of(
                "provider", List.of(node(Map.of("id", "p", "protocol", "openai-responses"))),
                "credential", List.of(node(Map.of("id", "c", "enabled", true, "providerId", "p"))),
                "deployment", List.of(
                        deployment(model, "responses-only", Map.of()),
                        deployment(UUID.randomUUID().toString(), "full-target",
                                Map.of("adapter", "openai", "addressMode", "full-url",
                                        "requestUrl", "https://private.invalid/chat")),
                        deployment(compatible, "plain-chat",
                                Map.of("adapter", "openai", "addressMode", "model-base")),
                        deployment(UUID.randomUUID().toString(), "unknown", Map.of("adapter", "other"))),
                "agent-resource", List.of(resource("skill", "物流"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pi", "google-adk"})
    void runtimeOnlyFiltersTargetModelsAndNeverFillsAnEmptySelection(String runtime) throws Exception {
        String compatible = UUID.randomUUID().toString();
        var catalog = runtimeCatalog(compatible);
        assertTrue(catalog.usesResponses(model));
        assertFalse(catalog.usesResponses(compatible));
        var draft = (ObjectNode) session.get("draft");
        assertEquals(3, catalog.models.size());
        assertEquals(node(List.of("agentscope")), catalog.models.at("/0/runtimes"));
        assertEquals(node(List.of("agentscope")), catalog.models.at("/1/runtimes"));
        assertEquals(node(List.of("agentscope", "pi", "google-adk")), catalog.models.at("/2/runtimes"));
        assertFalse(catalog.models.toString().contains("private.invalid"));
        assertEquals(catalog.references, catalog.referencesFor(draft));
        assertEquals(model, catalog.availableModel(model, draft));
        draft.put("runtime", runtime).putNull("deploymentId");
        assertNull(catalog.availableModel(model, draft));
        assertEquals(compatible, catalog.availableModel(compatible, draft));
        assertEquals(model, catalog.availableModel(model));
        var ctx = JSON.readTree(BuilderProposal.context(session, catalog, "继续"));
        assertFalse(ctx.has("defaultModel"));
        assertEquals(node(Map.of("model3", "plain-chat (plain-chat)", "skill4", "物流")), ctx.get("catalog"));
        assertFalse(ctx.toString().contains("responses-only"));
        assertFalse(ctx.toString().contains("full-target"));
        suggest(catalog, node(Map.of("name", "订单专员")));
        assertTrue(draft.get("deploymentId").isNull());
        assertEquals(model, session.get("builderDeploymentId").asText());
        session.put("mode", "step");
        suggest(catalog, node(Map.of("deploymentId", "model3")));
        assertEquals(compatible, session.at("/pending/deploymentId").asText());
        assertTrue(draft.get("deploymentId").isNull());
        BuilderProposal.decide(session, "approve");
        assertEquals(compatible, draft.path("deploymentId").asText());
        assertEquals(runtime, draft.path("runtime").asText());
        ctx = JSON.readTree(BuilderProposal.context(session, catalog, "继续"));
        assertEquals("model3", ctx.get("defaultModel").asText());
        assertEquals("model3", ctx.at("/draft/deploymentId").asText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"pi", "google-adk"})
    void incompatibleAliasesCannotBeProposedOrBlockUnrelatedEdits(String runtime) throws Exception {
        var catalog = runtimeCatalog(UUID.randomUUID().toString());
        var draft = (ObjectNode) session.get("draft");
        draft.put("runtime", runtime).put("deploymentId", model);
        var ctx = JSON.readTree(BuilderProposal.context(session, catalog, "修改名称"));
        assertFalse(ctx.has("defaultModel"));
        assertTrue(ctx.at("/draft/modelIncompatible").asBoolean());
        assertFalse(ctx.toString().contains("model1"));
        suggest(catalog, node(Map.of("name", "物流专员")));
        assertEquals("物流专员", draft.path("name").asText());
        assertEquals(model, draft.get("deploymentId").asText());
        for (String ref : List.of("model1", "model2")) {
            assertEquals("BUILDER_INVALID_PROPOSAL", assertThrows(Failure.class,
                    () -> suggest(catalog, node(Map.of("deploymentId", ref)))).getMessage());
            var member = Map.of("id", "m", "name", "物流", "role", "查询配送", "deploymentId", ref);
            var execution = Map.of("collaboration", "supervisor", "members", List.of(member));
            assertEquals("BUILDER_INVALID_PROPOSAL", assertThrows(Failure.class,
                    () -> suggest(catalog, node(Map.of("execution", execution)))).getMessage());
        }
        assertEquals(runtime, draft.path("runtime").asText());
        draft.put("runtime", "agentscope");
        assertEquals("model1", catalog.describe(draft).get("deploymentId").asText());
        assertEquals(catalog.references, catalog.referencesFor(draft));
    }

    @Test
    void omittedBindingsFollowTheSameMemberAcrossReorderingAndOnlyEmptyListsRemove() {
        var skill = resource("skill", "工单");
        var mcp = resource("mcp", "物流");
        var catalog = catalog(skill, mcp);
        var proposal = JSON.createObjectNode();
        var members = proposal.putObject("execution").put("collaboration", "supervisor").putArray("members");
        var first = members.addObject().put("id", "first").put("name", "校对")
                .put("role", "核实").put("deploymentId", "");
        first.putArray("skillVersionIds").add("skill2");
        first.putArray("mcpConnectionIds").add("mcp3");
        suggest(catalog, proposal);
        BuilderProposal.decide(session, "approve");
        first.remove("skillVersionIds");
        first.putArray("mcpConnectionIds");
        members.insertObject(0).put("id", "new").put("name", "客服")
                .put("role", "联系客户").put("deploymentId", "");
        suggest(catalog, proposal);
        assertFalse(session.at("/pending/execution/members/0").has("skillVersionIds"));
        assertEquals(skill.get("versionId"), session.at("/pending/execution/members/1/skillVersionIds/0"));
        assertTrue(session.at("/pending/execution/members/1/mcpConnectionIds").isEmpty());
        assertEquals(mcp.get("versionId"), session.at("/draft/execution/members/0/mcpConnectionIds/0"));
        BuilderProposal.decide(session, "approve");
        assertTrue(session.at("/draft/execution/members/1/mcpConnectionIds").isEmpty());
        BuilderProposal.decide(session, "undo");
        assertEquals(mcp.get("versionId"), session.at("/draft/execution/members/0/mcpConnectionIds/0"));
    }

    @Test
    void rejectsWrongTypesUnknownAliasesAndAttemptsToSwitchRuntime() {
        var skill = resource("skill", "工单");
        var catalog = catalog(skill);
        var draft = (ObjectNode) session.get("draft");
        for (var runtime : List.of("agentscope", "pi", "google-adk")) {
            draft.put("runtime", runtime);
            assertEquals(runtime, catalog.describe(draft).path("runtime").asText());
        }
        assertThrows(Failure.class, () -> suggest(catalog, node(Map.of("runtime", "pi"))));
        assertEquals("google-adk", session.at("/draft/runtime").asText());
        var proposal = JSON.createObjectNode();
        var execution = proposal.putObject("execution").put("collaboration", "supervisor");
        var child = execution.putArray("members").addObject().put("id", "audit").put("name", "核实")
                .put("role", "核实").put("deploymentId", "");
        for (String bad : List.of("skill2", "mcp999", skill.get("versionId").asText())) {
            child.putArray("mcpConnectionIds").add(bad);
            assertEquals("BUILDER_INVALID_PROPOSAL", assertThrows(Failure.class,
                    () -> suggest(catalog, proposal)).getMessage());
        }
        draft.set("execution", execution);
        assertEquals("BUILDER_RESOURCE_UNAVAILABLE", assertThrows(Failure.class,
                () -> catalog.describe(draft)).getMessage());
    }

    @Test
    void hintsUseCatalogAliasesAndOnlyApprovedMetadata() throws Exception {
        var skill = resource("skill", "整理工单");
        skill.putObject("manifest").put("description", " 按类别整理\n工单 ")
                .put("instructions", "PRIVATE").putArray("files").add("PRIVATE");
        var mcp = resource("mcp", "查订单");
        mcp.putObject("manifest").put("readOnly", true).put("url", "https://private.invalid")
                .put("sourceConfiguration", "PRIVATE").putArray("allowedTools")
                .add("order.get").add("not a tool").add("https://private.invalid").addObject()
                .put("name", "PRIVATE");
        var memory = resource("memory", "偏好");
        memory.putObject("manifest").put("text", "PRIVATE").put("description", "PRIVATE");
        var catalog = catalog(skill, mcp, memory);
        String encoded = BuilderProposal.context(session, catalog, "能做什么");
        var ctx = JSON.readTree(encoded);
        assertEquals(catalog.references, ctx.get("catalog"));
        assertEquals(node(Map.of(
                "skill2", Map.of("description", "按类别整理 工单"),
                "mcp3", Map.of("readOnly", true, "allowedTools", List.of("order.get")))),
                ctx.get("resourceHints"));
        assertFalse(encoded.contains(model));
        assertFalse(encoded.contains("PRIVATE"));
        assertFalse(encoded.contains("private.invalid"));
        for (var item : List.of(skill, mcp, memory)) {
            assertFalse(encoded.contains(item.get("id").asText()));
            assertFalse(encoded.contains(item.get("versionId").asText()));
        }
    }

    @Test
    void checkWholeDescriptionsBeforeTakingAnExcerptWithoutSplittingSurrogates() throws Exception {
        var skill = resource("skill", "整理工单");
        var manifest = skill.putObject("manifest");
        manifest.put("description", "单".repeat(158) + "📦配送进度");
        var ctx = JSON.readTree(BuilderProposal.context(session, catalog(skill), "查询"));
        assertEquals("单".repeat(158) + "📦…", ctx.at("/resourceHints/skill2/description").asText());
        for (String privateText : List.of("https://private.invalid", "token=PRIVATE", "密码：PRIVATE")) {
            manifest.put("description", "单".repeat(156) + privateText);
            ctx = JSON.readTree(BuilderProposal.context(session, catalog(skill), "查询"));
            assertFalse(ctx.has("resourceHints"));
            assertEquals("整理工单", ctx.at("/catalog/skill2").asText());
        }
    }

    @Test
    void dropOptionalHintsBeforeHistoryAndNeverTruncateTheDraftOrInput() throws Exception {
        var skill = resource("skill", "工单");
        skill.putObject("manifest").put("description", "核实进度");
        var catalog = catalog(skill);
        String input = "继续";
        session.withArray("turns").addObject().put("input", "查询").put("reply", "已整理");
        var base = (ObjectNode) JSON.readTree(BuilderProposal.context(session, catalog, input));
        base.remove("resourceHints");
        var draft = (ObjectNode) session.get("draft");
        int room = 32768 - base.toString().length();
        String text = "单".repeat(room);
        draft.put("systemPrompt", text);
        String encoded = BuilderProposal.context(session, catalog, input);
        assertEquals(32768, encoded.length());
        var ctx = JSON.readTree(encoded);
        assertFalse(ctx.has("resourceHints"));
        assertEquals(1, ctx.path("history").size());
        assertEquals(text, ctx.at("/draft/systemPrompt").asText());
        draft.put("systemPrompt", text + "单");
        ctx = JSON.readTree(BuilderProposal.context(session, catalog, input));
        assertTrue(ctx.path("history").isEmpty());
        assertEquals(input, ctx.get("input").asText());
        assertEquals(catalog.references, ctx.get("catalog"));
        draft.put("systemPrompt", "单".repeat(32768));
        assertEquals("BUILDER_CONTEXT_TOO_LARGE", assertThrows(Failure.class,
                () -> BuilderProposal.context(session, catalog, input)).getMessage());
    }
}
