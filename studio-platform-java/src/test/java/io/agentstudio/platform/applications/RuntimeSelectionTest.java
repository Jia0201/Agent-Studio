package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.models.ProviderCatalog;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.validation.RuntimePolicy;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

class RuntimeSelectionTest {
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
        assertEquals("PUBLICATION_REQUIRES_AGENTSCOPE",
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
