package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.models.ProviderCatalog;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The real model catalog, isolated H2 workspace and synthetic credentials. No provider calls. */
class AgentParameterSettingsTest {
    private final AgentApplicationsApiTest fixture = new AgentApplicationsApiTest();
    private String gpt;

    @BeforeEach
    void setup() throws Exception {
        fixture.setup();
        gpt = deploy("openai", "gpt-5.6-sol");
    }

    private String deploy(String provider, String model) throws Exception {
        var input = JSON.createObjectNode()
                .put("idempotencyKey", UUID.randomUUID().toString())
                .put("apiKey", UUID.randomUUID().toString());
        input.putArray("modelIds").add(model);
        var result = new ProviderCatalog(fixture.resources)
                .importConnection(fixture.actor, provider, input);
        return node(result).at("/deploymentIds/0").asText();
    }

    private JsonNode create(String deployment) throws Exception {
        var in = node(Map.of("name", "测试助手", "kind", "single", "templateKey", "single",
                "deploymentId", deployment, "systemPrompt", "测试指令"));
        return fixture.api.create(fixture.actor, in, UUID.randomUUID().toString());
    }

    private JsonNode save(JsonNode current, ObjectNode member) throws Exception {
        var definition = (ObjectNode) current.at("/draft/definition").deepCopy();
        definition.withArray("members").set(0, member);
        return fixture.api.save(fixture.actor, current.at("/application/id").asText(),
                1, node(Map.of("definition", definition)));
    }

    private ObjectNode member(JsonNode agent) {
        return agent.at("/draft/definition/members/0").deepCopy();
    }

    private JsonNode effective(JsonNode agent, long revision) throws Exception {
        return fixture.store.get(fixture.actor.principal(), agent.at("/application/id").asText(),
                revision).at("/definition/members/0/parameters");
    }

    private void defaults(String deployment, String key, Object value) throws Exception {
        var current = node(fixture.resources.parameterSettings(fixture.actor, deployment, "chat"));
        fixture.resources.parameterDefaults(fixture.actor, deployment,
                node(Map.of("operation", "chat", "expectedDefinitionVersion",
                        current.path("parameterDefinitionVersion").asLong(), "settings",
                        Map.of(key, Map.of("mode", "custom", "value", value)))));
    }

    @Test
    void topKRequiresModelSupportAndPreservesZero() throws Exception {
        var unsupported = create(gpt);
        var first = member(unsupported);
        first.putObject("parameterSettings").putObject("top_k").put("mode", "custom").put("value", 0);
        assertEquals("PARAMETER_UNSUPPORTED",
                assertThrows(ModelParameters.MemberFailure.class, () -> save(unsupported, first)).getMessage());

        var supported = create(deploy("qwen", "qwen3.7-flash"));
        var second = member(supported);
        var topK = second.putObject("parameterSettings").putObject("top_k").put("mode", "custom");
        topK.put("value", 1.5);
        assertEquals("PARAMETER_TYPE",
                assertThrows(ModelParameters.MemberFailure.class, () -> save(supported, second)).getMessage());
        topK.put("value", 0);
        assertEquals(0, effective(save(supported, second), 2).path("top_k").asInt(-1));
    }

    @Test
    void responsesRouteRejectsTopKAndIgnoresAnObsoletePersonalDefault() throws Exception {
        var model = (ObjectNode) fixture.resources.get(
                fixture.actor, "deployment", deploy("qwen", "qwen3.7-flash"));
        ((ObjectNode) model.at("/config/endpointConfig/chat")).put("adapter", "openai-responses");
        var settings = JSON.createObjectNode();
        settings.putObject("top_k").put("mode", "custom").put("value", 18);
        model.putObject("personalDefaults").set("chat", settings);
        assertFalse(ModelParameters.forMember(model, JSON.createObjectNode(), 1).has("top_k"));
        assertEquals("PARAMETER_UNSUPPORTED", assertThrows(ModelParameters.MemberFailure.class,
                () -> ModelParameters.forMember(model, settings, 1)).getMessage());
    }

    @Test
    void memberInputLimitIsIndependentOfProviderParametersAndCannotExceedCapacity() throws Exception {
        fixture.resources.updateModel(fixture.actor, gpt, node(Map.of("contextWindow", 2048)));
        var agent = create(gpt);
        var member = member(agent);
        for (var value : JSON.readTree("[0,-1,1.5,null,\"1024\",2049,2147483648]")) {
            member.set("maxInputTokens", value);
            var failure = assertThrows(ModelParameters.MemberFailure.class, () -> save(agent, member));
            assertEquals(0, failure.memberIndex());
            assertEquals("最大输入 Token", failure.parameterLabel());
        }
        member.put("maxInputTokens", 2048);
        var updated = save(agent, member);
        assertEquals(2048, member(updated).path("maxInputTokens").asInt());
        assertFalse(member(agent).has("maxInputTokens"));
        assertTrue(effective(updated, 2).isEmpty());
    }

    @Test
    void createsAndSavesSolWithNoOverrides() throws Exception {
        var agent = create(gpt);
        var saved = save(agent, member(agent).put("systemPrompt", "编辑后"));
        assertTrue(effective(saved, 2).isEmpty());
    }

    @Test
    void inheritedZeroStaysPinnedButDoesNotBecomeAnOverrideWhenChangingModel() throws Exception {
        String qwen = deploy("qwen", "qwen3.7-flash");
        defaults(qwen, "temperature", 0);
        var agent = create(qwen);
        assertEquals(0, effective(agent, 1).path("temperature").asInt(-1));
        var updated = save(agent, member(agent).put("deploymentId", gpt));
        assertTrue(effective(updated, 2).isEmpty());
        assertEquals(0, effective(agent, 1).path("temperature").asInt(-1));
    }

    @Test
    void obsoletePersonalDefaultDoesNotBreakSettingsReadOrDraftCreation() throws Exception {
        var input = JSON.createObjectNode()
                .put("name", "测试模型")
                .put("model", "controlled")
                .put("baseUrl", "http://127.0.0.1:18107/v1")
                .put("protocol", "openai")
                .put("apiKey", UUID.randomUUID().toString());
        input.putObject("capabilities").putArray("operations").add("chat");
        input.withObject("capabilities").putArray("parameters").add("temperature");
        var resources = fixture.resources;
        String id = resources.createModel(fixture.actor, input).path("id").asText();
        defaults(id, "temperature", 0);
        var capabilities = Map.of("operations", List.of("chat"), "parameters", List.of("max_tokens"));
        resources.updateModel(fixture.actor, id, node(Map.of("capabilities", capabilities)));
        var view = node(resources.parameterSettings(fixture.actor, id, "chat"));
        assertTrue(view.path("resolvedParameters").isEmpty());
        assertTrue(effective(create(id), 1).isEmpty());
        var stored = resources.get(fixture.actor, "deployment", id);
        assertEquals(0, stored.at("/personalDefaults/chat/temperature/value").asInt(-1));
    }

    @Test
    void obsoletePlatformDefaultsDoNotMaskInvalidNewOverrides() throws Exception {
        var model = fixture.resources.get(fixture.actor, "deployment", gpt);
        var definitions = ModelParameters.definitions(model, "chat");
        var temperature = (ObjectNode) definitions.findParents("key").stream()
                .filter(d -> "temperature".equals(d.path("key").asText())).findFirst().orElseThrow();
        temperature.put("platformDefaultMode", "custom").put("platformDefaultValue", 0);
        var settings = JSON.createObjectNode();
        assertFalse(ModelParameters.resolve(definitions, settings).parameters().has("temperature"));
        settings.putObject("temperature").put("mode", "custom").put("value", 0);
        var error = assertThrows(Failure.class, () -> ModelParameters.resolve(definitions, settings));
        assertEquals("PARAMETER_UNSUPPORTED", error.getMessage());
    }

    @Test
    void agentOverridesStillRespectModelConditions() throws Exception {
        String deep = deploy("deepseek", "deepseek-v4-flash");
        defaults(deep, "thinking_mode", "enabled");
        var agent = create(deep);
        var member = member(agent);
        member.putObject("parameterSettings").putObject("temperature")
                .put("mode", "custom").put("value", 0);
        var error = assertThrows(ModelParameters.MemberFailure.class, () -> save(agent, member));
        assertEquals("PARAMETER_DISABLED", error.getMessage());
        assertTrue(error.guidance().startsWith("第 1 位成员的「温度」"));
    }

    @Test
    void incompatibleExplicitOverridesAreRejectedWithoutChangingTheDraft() throws Exception {
        var agent = create(gpt);
        var member = member(agent);
        member.putObject("parameterSettings").putObject("temperature")
                .put("mode", "custom").put("value", 0);
        var failure = assertThrows(Failure.class, () -> save(agent, member));
        assertEquals("PARAMETER_UNSUPPORTED", failure.getMessage());
        assertTrue(effective(agent, 1).isEmpty());
        member.putObject("parameterSettings").putObject("max_tokens")
                .put("mode", "custom").put("value", 128);
        assertEquals(128, effective(save(agent, member), 2).path("max_tokens").asInt());
    }

    @Test
    void playgroundOnlyDefaultsDoNotBlockAgentCreationOrOverwritePersonalPreferences()
            throws Exception {
        defaults(gpt, "reasoning_effort", "medium");
        var agent = create(gpt);
        assertTrue(effective(agent, 1).isEmpty());
        var view = node(fixture.resources.parameterSettings(fixture.actor, gpt, "chat"));
        assertEquals("medium", view.at("/personalDefaults/reasoning_effort/value").asText());
        var member = member(agent);
        member.putObject("parameterSettings").putObject("reasoning_effort")
                .put("mode", "custom").put("value", "medium");
        var failure = assertThrows(Failure.class, () -> save(agent, member));
        assertEquals("AGENT_PARAMETER_NOT_MIGRATED_REASONING_EFFORT", failure.getMessage());
    }
}
