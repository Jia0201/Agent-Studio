package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.models.ProviderCatalog;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RuntimePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

class RuntimeSelectionTest {
    @ParameterizedTest
    @CsvSource({"pi,EXECUTION", "google-adk,EXECUTION", "pi,REQUIRED", "google-adk,REQUIRED"})
    void scopedWorkbenchFreezesAndCompilesTheSameResponsesDeployment(String runtime, SessionMode mode)
            throws Exception {
        var f = new AgentApplicationsApiTest();
        f.setup();
        var resources = new Resources(f.db, new byte[32], Set.of(), Set.of(), mode);
        f.store.freezeWith(new ExecutionResources(resources)::freezeDefinition);
        var app = new AgentApplicationsApi(f.store, resources, null);
        var source = JSON.createObjectNode().put("idempotencyKey", UUID.randomUUID().toString())
                .put("apiKey", UUID.randomUUID().toString());
        source.putArray("modelIds").add("gpt-6-astra");
        var connection = node(new ProviderCatalog(resources).importConnection(f.actor, "openai", source));
        String deployment = connection.at("/deploymentIds/0").asText();
        var input = JSON.createObjectNode().put("name", "协议验证").put("deploymentId", deployment)
                .put("systemPrompt", "只返回测试标记").put("runtime", runtime);
        var catalog = BuilderCatalog.modelsOnly(resources, f.actor);
        assertEquals(deployment, catalog.availableModel(deployment, input));
        assertTrue(catalog.models.at("/0/runtimes").toString().contains(runtime));
        assertNull(BuilderCatalog.modelsOnly(f.resources, f.actor).availableModel(deployment, input));
        var created = app.create(f.actor, input, "scoped-responses");
        var owner = f.actor.principal();
        var saved = f.store.get(owner, created.at("/application/id").textValue(), 1L);
        var fixtures = JSON.createObjectNode();
        fixtures.putArray("vaultIds");
        var compiled = new DefinitionCompiler(fixtures, resources).compile(owner, saved);
        var id = compiled.path("model").asText();
        assertTrue(id.matches("studio:[a-f0-9]{64}"));
        var pin = JSON.readTree(new CompiledSnapshots(f.db, resources).model(id.substring(7)));
        assertEquals("openai-responses", pin.path("protocol").asText());
        assertEquals("platform-version", pin.path("credentialRef").asText());
        assertEquals(deployment, pin.at("/source/deploymentId").asText());
        assertTrue(pin.path("baseUrl").asText().endsWith("/responses"));
        assertEquals("MODEL_PROTOCOL_REQUIRES_AGENTSCOPE", assertThrows(Failure.class,
                () -> new DefinitionCompiler(fixtures, f.resources).compile(owner, saved)).getMessage());
        assertTrue(RuntimePolicy.supportsProtocol(input, "openai-chat-full", mode));
        for (String unsupported : Set.of("anthropic", "unknown"))
            assertFalse(RuntimePolicy.supportsProtocol(input, unsupported, mode));
    }

    @Test
    void verifiesTheActualDeploymentProtocolBeforeSaving() throws Exception {
        var f = new AgentApplicationsApiTest();
        f.setup();
        f.store.freezeWith(new ExecutionResources(f.resources)::freezeDefinition);
        var source = JSON.createObjectNode()
                .put("idempotencyKey", UUID.randomUUID().toString())
                .put("apiKey", UUID.randomUUID().toString());
        source.putArray("modelIds").add("gpt-6-astra");
        var connection = node(new ProviderCatalog(f.resources).importConnection(f.actor, "openai", source));
        var input = JSON.createObjectNode()
                .put("name", "客服")
                .put("deploymentId", connection.at("/deploymentIds/0").asText())
                .put("runtime", "pi");
        assertEquals("MODEL_PROTOCOL_REQUIRES_AGENTSCOPE",
                assertThrows(Failure.class, () -> f.api.create(f.actor, input, "bad-route")).getMessage());
        var created = f.api.create(f.actor, input.put("runtime", "agentscope"), "ok-route");
        assertEquals("agentscope", created.at("/draft/definition/runtime").asText());
    }

    @Test
    void workbenchRoundTripRetainsAnOmittedEngineAndOnlyChangesTheNewRevision() throws Exception {
        var f = new AgentApplicationsApiTest();
        f.setup();
        var input = JSON.createObjectNode().put("name", "客服").put("runtime", "pi");
        var created = f.api.create(f.actor, input, "pin");
        String id = created.at("/application/id").asText();
        assertEquals("pi", created.at("/draft/definition/runtime").asText());
        var draft = (ObjectNode) created.at("/draft/definition").deepCopy();
        draft.remove("runtime");
        var saved = f.api.save(f.actor, id, 1, node(Map.of("definition", draft)));
        assertEquals("pi", saved.at("/draft/definition/runtime").asText());
        draft.put("runtime", "google-adk");
        var updated = f.api.save(f.actor, id, 2, node(Map.of("definition", draft)));
        assertEquals("google-adk", updated.at("/draft/definition/runtime").asText());
        assertEquals("pi", f.store.get(f.actor.principal(), id, 1L).at("/definition/runtime").asText());
        var latest = f.store.get(f.actor.principal(), id, null);
        assertEquals("google-adk", latest.at("/definition/runtime").asText());
        var publisher = new AgentPublications(f.store, f.resources, null);
        assertEquals("AGENT_RUNTIME_UNAVAILABLE",
                assertThrows(Failure.class, () -> publisher.registered(f.actor, latest)).getMessage());
        assertThrows(Failure.class, () -> f.api.create(f.actor, input.put("runtime", "unknown"), "bad"));
    }

    @Test
    void rejectsUnsupportedCombinationsRatherThanDroppingChoices() throws Exception {
        var f = new AgentApplicationsApiTest();
        f.setup();
        var request = JSON.createObjectNode().put("name", "客服").put("runtime", "pi");
        request.set("execution", CreationExecution.defaults().put("mode", "plan"));
        assertEquals("EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE",
                assertThrows(Failure.class, () -> f.api.create(f.actor, request, "plan")).getMessage());
        request.put("kind", "multi").put("templateKey", "supervisor");
        request.set("execution", CreationExecution.defaults().put("collaboration", "supervisor"));
        assertEquals("FIXED_TEAM_REQUIRES_AGENTSCOPE",
                assertThrows(Failure.class, () -> f.api.create(f.actor, request, "team")).getMessage());
        var pinned = JSON.createObjectNode().put("runtime", "google-adk");
        pinned.putArray("members").addObject().putArray("memoryBindings").addObject();
        assertEquals("MEMORY_REQUIRES_AGENTSCOPE",
                assertThrows(Failure.class, () -> RuntimePolicy.validate(pinned)).getMessage());
        assertEquals("MODEL_PROTOCOL_REQUIRES_AGENTSCOPE",
                assertThrows(Failure.class, () -> RuntimePolicy.validateProtocol(pinned, "openai-responses"))
                        .getMessage());
        assertThrows(Failure.class, () -> RuntimePolicy.validateProtocol(pinned, "openai-chat-full"));
        assertThrows(Failure.class, () -> RuntimePolicy.validateProtocol(pinned, "anthropic"));
        RuntimePolicy.validateProtocol(pinned, null);
        RuntimePolicy.validateProtocol(pinned.put("runtime", "agentscope"), "openai-responses");
        RuntimePolicy.validateProtocol(pinned, "anthropic");
    }
}
