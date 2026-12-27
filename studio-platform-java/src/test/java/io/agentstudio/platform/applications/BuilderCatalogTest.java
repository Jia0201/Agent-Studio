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

    @Test
    void knowledgeBindingRetainsVersionAndRequiresExplicitReview() {
        var pin = node(Map.of("id", UUID.randomUUID().toString(), "revision", "2"));
        suggest(node(Map.of("knowledgeBindings", List.of(pin))));
        assertEquals(pin, session.at("/pending/knowledgeBindings/0"));
        assertTrue(session.at("/draft/knowledgeBindings").isMissingNode());
        BuilderProposal.decide(session, "approve");
        assertEquals(pin, session.at("/draft/knowledgeBindings/0"));
    }

    private static ObjectNode resource(String type, String name) {
        return JSON.createObjectNode().put("type", type).put("name", name)
                .put("versionId", UUID.randomUUID().toString()).put("id", UUID.randomUUID().toString());
    }

    private void suggest(JsonNode changes) {
        var result = new BuilderRuntime.Result(
                node(Map.of("reply", "建议", "changes", changes)).toString(), "session", "run");
        BuilderProposal.propose(session, "修改分工", result);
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
        var draft = (ObjectNode) session.get("draft");
        assertEquals(3, catalog.models.size());
        assertEquals(node(List.of("agentscope")), catalog.models.at("/0/runtimes"));
        assertEquals(node(List.of("agentscope")), catalog.models.at("/1/runtimes"));
        assertEquals(node(List.of("agentscope", "pi", "google-adk")), catalog.models.at("/2/runtimes"));
        assertFalse(catalog.models.toString().contains("private.invalid"));
        assertEquals(model, catalog.availableModel(model, draft));
        draft.put("runtime", runtime).putNull("deploymentId");
        assertNull(catalog.availableModel(model, draft));
        assertEquals(compatible, catalog.availableModel(compatible, draft));
        assertEquals(model, catalog.availableModel(model));
        suggest(node(Map.of("name", "订单专员")));
        assertTrue(draft.get("deploymentId").isNull());
        assertEquals(model, session.get("builderDeploymentId").asText());
        session.put("mode", "step");
        suggest(node(Map.of("deploymentId", compatible)));
        assertEquals(compatible, session.at("/pending/deploymentId").asText());
        assertTrue(draft.get("deploymentId").isNull());
        BuilderProposal.decide(session, "approve");
        assertEquals(compatible, draft.path("deploymentId").asText());
        assertEquals(runtime, draft.path("runtime").asText());
    }

    @Test
    void omittedBindingsFollowTheSameMemberAcrossReorderingAndOnlyEmptyListsRemove() {
        var skill = resource("skill", "工单");
        var mcp = resource("mcp", "物流");
        var proposal = JSON.createObjectNode();
        var members = proposal.putObject("execution").put("collaboration", "supervisor").putArray("members");
        var first = members.addObject().put("id", "first").put("name", "校对")
                .put("role", "核实").put("deploymentId", "");
        first.putArray("skillVersionIds").add(skill.get("versionId"));
        first.putArray("mcpConnectionIds").add(mcp.get("versionId"));
        suggest(proposal);
        BuilderProposal.decide(session, "approve");
        first.remove("skillVersionIds");
        first.putArray("mcpConnectionIds");
        members.insertObject(0).put("id", "new").put("name", "客服")
                .put("role", "联系客户").put("deploymentId", "");
        suggest(proposal);
        assertFalse(session.at("/pending/execution/members/0").has("skillVersionIds"));
        assertEquals(skill.get("versionId"), session.at("/pending/execution/members/1/skillVersionIds/0"));
        assertTrue(session.at("/pending/execution/members/1/mcpConnectionIds").isEmpty());
        assertEquals(mcp.get("versionId"), session.at("/draft/execution/members/0/mcpConnectionIds/0"));
        BuilderProposal.decide(session, "approve");
        assertTrue(session.at("/draft/execution/members/1/mcpConnectionIds").isEmpty());
        BuilderProposal.decide(session, "undo");
        assertEquals(mcp.get("versionId"), session.at("/draft/execution/members/0/mcpConnectionIds/0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"step", "smart", "auto"})
    void runtimeAndDependentSettingsChangeAsOneUnit(String mode) throws Exception {
        var compatible = UUID.randomUUID().toString();
        session.put("mode", mode);
        var original = (ObjectNode) session.get("draft");
        original.put("deploymentId", model);
        original.withObject("/execution").putObject("harnessCompaction").put("triggerMessages", 60);
        var before = original.deepCopy();
        var patch = JSON.createObjectNode();
        patch.putObject("execution").put("maxIterations", 6);
        patch.put("deploymentId", compatible).put("runtime", "pi");
        suggest(patch);
        if (!mode.equals("auto")) {
            assertEquals(before, session.get("draft"));
            assertEquals("pi", session.at("/pending/runtime").asText());
            assertEquals(compatible, session.at("/pending/deploymentId").asText());
            BuilderProposal.decide(session, "reject");
            assertEquals(before, session.get("draft"));
            suggest(patch);
            BuilderProposal.decide(session, "approve");
        }
        assertEquals("pi", session.at("/draft/runtime").asText());
        assertFalse(session.at("/draft/execution").has("harnessCompaction"));
        assertEquals(6, session.at("/draft/execution/maxIterations").asInt());
        assertEquals(compatible, session.at("/draft/deploymentId").asText());
        assertEquals(model, session.path("builderDeploymentId").asText());
        assertTrue(session.path("turns").toString().contains("执行底座 → Pi"));
        BuilderProposal.decide(session, "undo");
        assertEquals(before, session.get("draft"));
    }

    @Test
    void changingRuntimeDoesNotGuessAModelOrReassignTheAssistant() {
        var draft = (ObjectNode) session.get("draft");
        draft.put("deploymentId", model);
        session.put("mode", "auto");
        suggest(node(Map.of("runtime", "google-adk")));
        assertEquals(model, draft.path("deploymentId").asText());
        assertEquals(model, session.path("builderDeploymentId").asText());
        draft.withObject("/execution").putObject("adkCompaction").put("compactionInterval", 8).put("overlapSize", 1);
        suggest(node(Map.of("runtime", "google-adk")));
        assertTrue(draft.get("execution").has("adkCompaction"));
        suggest(node(Map.of("runtime", "agentscope")));
        assertFalse(draft.get("execution").has("adkCompaction"));
        assertThrows(Failure.class, () -> suggest(node(Map.of("runtime", "unknown"))));
        assertThrows(Failure.class, () -> suggest(node(Map.of("execution", Map.of("runtime", "pi")))));
    }

    @Test
    void cardProposalNeedsConfirmationWithoutLoadingCardContents() {
        String card = UUID.randomUUID().toString();
        suggest(node(Map.of("a2uiCardIds", List.of(card))));
        assertTrue(session.at("/pending/a2uiEnabled").asBoolean());
        assertFalse(session.at("/draft/a2uiEnabled").asBoolean());
        BuilderProposal.decide(session, "approve");
        assertEquals(card, session.at("/draft/a2uiCardIds/0").asText());
        assertFalse(session.path("turns").toString().contains(card));
    }
}
