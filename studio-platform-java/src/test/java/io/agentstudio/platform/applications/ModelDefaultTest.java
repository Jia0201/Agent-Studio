package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.util.*;

class ModelDefaultTest {
    private final String first = UUID.randomUUID().toString();
    private final String second = UUID.randomUUID().toString();

    private JsonNode deployment(String id, String model, String credential, String operation) {
        return node(
                Map.of(
                        "id",
                        id,
                        "name",
                        "Connection",
                        "providerId",
                        "p",
                        "credentialId",
                        credential,
                        "config",
                        Map.of(
                                "model",
                                model,
                                "capabilities",
                                Map.of("operations", List.of(operation)))));
    }

    private BuilderCatalog catalog(JsonNode... entries) {
        return new BuilderCatalog(
                Map.of(
                        "provider", List.of(node(Map.of("id", "p", "protocol", "openai"))),
                        "credential",
                                List.of(
                                        node(Map.of("id", "c", "providerId", "p", "enabled", true)),
                                        node(
                                                Map.of(
                                                        "id",
                                                        "revoked",
                                                        "providerId",
                                                        "p",
                                                        "enabled",
                                                        true,
                                                        "revoked",
                                                        true))),
                        "deployment", List.of(entries)));
    }

    @Test
    void onlyAgentCompatibleAdaptersCanBecomeTheDefault() {
        var supported = deployment(first, "one", "c", "chat");
        var other = deployment(second, "two", "c", "chat");
        ((ObjectNode) supported.path("config"))
                .putObject("endpointConfig")
                .putObject("chat")
                .put("adapter", "openai-responses")
                .put("addressMode", "full-url")
                .put("requestUrl", "https://example.org/v1/responses");
        ((ObjectNode) other.path("config"))
                .putObject("endpointConfig")
                .putObject("chat")
                .put("adapter", "unsupported");
        var catalog = catalog(supported, other);
        assertEquals(first, catalog.availableModel(first));
        assertNull(catalog.availableModel(second));
        assertEquals(1, catalog.models.size());
        assertFalse(catalog.models.toString().contains("example.org"));
    }

    @Test
    void preferenceIsScopedToUsableChatDeploymentsAndExplicitlyClearable() {
        var models =
                catalog(
                        deployment(first, "one", "c", "chat"),
                        deployment(second, "two", "c", "chat"));
        assertEquals(second, models.recommendedModel(second, "one"));
        assertEquals(first, models.recommendedModel(null, "one"));
        assertNull(models.recommendedModel(null, null));
        var choice = JSON.createObjectNode().put("deploymentId", second);
        assertEquals(second, ModelDefaultApi.selection(choice, models));
        for (var unavailable :
                List.of(
                        catalog(),
                        catalog(deployment(second, "two", "revoked", "chat")),
                        catalog(deployment(second, "two", "c", "image")),
                        catalog(
                                ((ObjectNode) deployment(second, "two", "c", "chat"))
                                        .put("enabled", false)))) {
            assertNull(unavailable.availableModel(second));
            assertEquals(
                    "MODEL_DEFAULT_UNAVAILABLE",
                    assertThrows(
                                    Failure.class,
                                    () -> ModelDefaultApi.selection(choice, unavailable))
                            .getMessage());
        }
        assertNull(ModelDefaultApi.selection(choice.putNull("deploymentId"), models));
        assertThrows(
                Failure.class,
                () -> ModelDefaultApi.selection(choice.put("userId", "other"), models));
        assertThrows(
                Failure.class, () -> ModelDefaultApi.selection(JSON.createObjectNode(), models));
        assertEquals(
                first,
                catalog(deployment(first, "one", "c", "chat")).recommendedModel(second, null));
    }

    @Test
    void latestManualModelGuidesNextTurnWithoutSwitchingAssistantOrLeakingIdentifiers()
            throws Exception {
        var models =
                catalog(
                        deployment(first, "one", "c", "chat"),
                        deployment(second, "two", "c", "chat"));
        var session =
                AgentBuilderApi.start(
                        UUID.randomUUID().toString(),
                        node(Map.of("mode", "step", "builderDeploymentId", first)));
        session.withArray("turns").addObject().put("input", "旧名称");
        var draft = (ObjectNode) session.get("draft");
        draft.put("name", "手动修改").put("systemPrompt", "先核对订单").put("deploymentId", second);
        ((ObjectNode) draft.get("execution")).put("steps", 9);
        var context = JSON.readTree(BuilderProposal.context(session, models, "继续"));
        assertEquals("手动修改", context.at("/draft/name").asText());
        assertEquals("先核对订单", context.at("/draft/systemPrompt").asText());
        assertEquals(9, context.at("/draft/execution/steps").asInt());
        assertEquals("model2", context.at("/draft/deploymentId").asText());
        assertEquals("model2", context.get("defaultModel").asText());
        assertEquals(first, session.get("builderDeploymentId").asText());
        assertFalse(context.toString().contains(second));
        assertFalse(context.toString().contains(first));
    }
}
