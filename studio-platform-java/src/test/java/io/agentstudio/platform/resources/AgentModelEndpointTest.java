package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.models.ProviderCatalog;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

class AgentModelEndpointTest {
    @ParameterizedTest
    @CsvSource({
        "openai,gpt-6-astra,openai-responses,https://api.openai.com/v1/responses",
        "anthropic,claude-sonnet-5,anthropic,https://api.anthropic.com/v1/messages"
    })
    void exactRouteIsBoundToTheDeploymentAndCheckedAgainForCredentials(
            String provider, String model, String protocol, String url) throws Exception {
        var fixture = new AgentApplicationsApiTest();
        fixture.setup();
        var execution = new ExecutionResources(fixture.resources);
        var secret = UUID.randomUUID().toString();
        var spec =
                JSON.createObjectNode()
                        .put("idempotencyKey", UUID.randomUUID().toString())
                        .put("apiKey", secret);
        spec.putArray("modelIds").add(model);
        var selected =
                node(
                        new ProviderCatalog(fixture.resources)
                                .importConnection(fixture.actor, provider, spec));
        String id = selected.at("/deploymentIds/0").asText();
        var pin =
                execution.model(fixture.actor.principal(), node(Map.of("id", id, "revision", "1")));
        assertEquals(model, pin.path("modelName").asText());
        assertEquals(protocol, pin.path("protocol").asText());
        assertEquals(url, pin.path("baseUrl").asText());
        assertFalse(pin.toString().contains(secret));
        String wire = JSON.writeValueAsString(pin);
        assertEquals(
                secret,
                execution.credential(
                        CompiledSnapshots.checkedPin(ConfigurationStore.hash(wire), wire)));
        for (var field : List.of("protocol", "baseUrl", "modelName")) {
            var forged =
                    pin.deepCopy()
                            .put(
                                    field,
                                    field.equals("baseUrl")
                                            ? "https://example.org/other"
                                            : "openai-chat-full");
            assertEquals(
                    403,
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> execution.credential(forged))
                            .status);
        }
        pin.remove("protocol");
        assertEquals(
                403,
                assertThrows(ConfigurationStore.Failure.class, () -> execution.credential(pin))
                        .status);
    }

    @Test
    void selectsPerDeploymentAdapterAndPreservesLegacyChatBase() throws Exception {
        var resources = new Resources(null, new byte[32], java.util.Set.of());
        var provider =
                JSON.createObjectNode()
                        .put("protocol", "openai")
                        .put("baseUrl", "https://example.org/v1/");
        var config = JSON.createObjectNode();
        config.putObject("capabilities").putArray("operations").add("chat");
        var chat = config.putObject("endpointConfig").putObject("chat");
        assertEquals(
                new AgentModelEndpoint("https://example.org/v1/", null),
                AgentModelEndpoint.resolve(resources, provider, config));
        provider.put("protocol", "anthropic");
        assertEquals(
                new AgentModelEndpoint("https://example.org/v1/messages", "anthropic"),
                AgentModelEndpoint.resolve(resources, provider, config));
        provider.put("protocol", "openai");
        chat.put("adapter", "anthropic")
                .put("addressMode", "model-base")
                .put("baseUrlOverride", "https://example.org/claude/v1");
        assertEquals(
                new AgentModelEndpoint("https://example.org/claude/v1/messages", "anthropic"),
                AgentModelEndpoint.resolve(resources, provider, config));
        chat.put("adapter", "openai-responses").put("addressMode", "inherit");
        assertEquals(
                new AgentModelEndpoint("https://example.org/v1/responses", "openai-responses"),
                AgentModelEndpoint.resolve(resources, provider, config));
        chat.put("addressMode", "model-base").put("baseUrlOverride", "https://example.org/v2");
        assertEquals(
                "https://example.org/v2/responses",
                AgentModelEndpoint.resolve(resources, provider, config).url());
        chat.put("adapter", "openai")
                .put("addressMode", "full-url")
                .put("requestUrl", "https://example.org/complete");
        assertEquals(
                new AgentModelEndpoint("https://example.org/complete", "openai-chat-full"),
                AgentModelEndpoint.resolve(resources, provider, config));
        chat.put("requestUrl", "http://127.0.0.1/private");
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> AgentModelEndpoint.resolve(resources, provider, config));
        chat.put("adapter", "unavailable");
        assertFalse(AgentModelEndpoint.supports(provider, config));
        assertEquals(
                422,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> AgentModelEndpoint.resolve(resources, provider, config))
                        .status);
    }
}
