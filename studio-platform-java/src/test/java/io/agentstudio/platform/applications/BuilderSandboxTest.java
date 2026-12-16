package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.*;
import static io.agentstudio.platform.persistence.Jdbc.node;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.persistence.BuilderStore;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

class BuilderSandboxTest {
    @Test
    void platformPolicyAloneRequiresIsolationForBothIndexes() throws Exception {
        var fixture = new AgentApplicationsApiTest();
        fixture.setup();
        var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", "required"));
        var gateway = new OfficialServiceClient(
                URI.create("http://127.0.0.1:1"), "test", JSON.createArrayNode(), 1, origins);
        var links = new ExecutionLinks(fixture.db.source, fixture.store,
                new DefinitionCompiler(JSON.createObjectNode(), fixture.resources), gateway);
        var builder = new AgentBuilderApi(new AgentApplicationsApi(fixture.store, fixture.resources, links), null);
        assertEquals("required", builder.index(fixture.actor, false).path("sandboxMode").asText());
        assertEquals("required", builder.index(fixture.actor, true).path("sandboxMode").asText());
    }

    @Test
    void defaultExecutionDoesNotSatisfyExplicitBuilderIsolation() throws Exception {
        var fixture = new AgentApplicationsApiTest();
        fixture.setup();
        var gateway = new OfficialServiceClient(URI.create("http://127.0.0.1:1"), "test",
                JSON.createArrayNode(), 1, new ServiceOrigins(Map.of()));
        var links = new ExecutionLinks(fixture.db.source, fixture.store,
                new DefinitionCompiler(JSON.createObjectNode(), fixture.resources), gateway);
        var apps = new AgentApplicationsApi(fixture.store, fixture.resources, links);
        var builder = new AgentBuilderApi(apps, null);
        assertEquals("execution", builder.index(fixture.actor, false).path("sandboxMode").asText());
        assertEquals("execution", builder.index(fixture.actor, true).path("sandboxMode").asText());
        var strict = new AgentBuilderApi(apps, null, true);
        var start = node(Map.of("action", "start", "revision", 0, "input", "助手",
                "mode", "smart", "builderDeploymentId", UUID.randomUUID().toString()));
        assertEquals("BUILDER_SESSION_SANDBOX_UNAVAILABLE", assertThrows(Failure.class,
                () -> strict.command(fixture.actor, UUID.randomUUID().toString(), "denied", start)).getMessage());
    }

    @Test
    void requiredBlocksNewGenerationOnlyWithoutFallingBack() throws Exception {
        var fixture = new AgentApplicationsApiTest();
        fixture.setup();
        var actor = fixture.actor;
        var principal = actor.principal();
        var builder = new AgentBuilderApi(fixture.api, null, true);
        var ordinary = new AgentBuilderApi(fixture.api, null);
        assertEquals("off", ordinary.index(actor, false).path("sandboxMode").asText());
        assertEquals("required", builder.index(actor, true).path("sandboxMode").asText());
        assertEquals("required", builder.index(actor, false).path("sandboxMode").asText());

        var start = node(Map.of("action", "start", "revision", 0, "input", "助手",
                "mode", "smart", "builderDeploymentId", UUID.randomUUID().toString()));
        var refused = assertThrows(Failure.class,
                () -> builder.command(actor, UUID.randomUUID().toString(), "denied", start));
        assertEquals(503, refused.status);
        assertEquals("BUILDER_SESSION_SANDBOX_UNAVAILABLE", refused.getMessage());

        var id = UUID.randomUUID().toString();
        var store = new BuilderStore(fixture.db);
        var lease = store.begin(principal, id, 0, "old",
                hash(JSON.writeValueAsString(JSON.convertValue(start, Object.class))), "start");
        var state = AgentBuilderApi.start(id, start).put("revision", 1).put("lastRequestKey", "old");
        store.complete(principal, lease, state, false);
        assertEquals(state, builder.command(actor, id, "old", start));
        var message = node(Map.of("action", "message", "revision", 1, "input", "更新"));
        assertEquals("BUILDER_SESSION_SANDBOX_UNAVAILABLE", assertThrows(Failure.class,
                () -> builder.command(actor, id, "refused", message)).getMessage());
        assertEquals(state, store.get(principal, id));
        ObjectNode draft = state.get("draft").deepCopy();
        draft.put("name", "手动修改").put("runtime", "pi");
        builder.command(actor, id, "manual", node(Map.of("action", "edit", "revision", 1, "draft", draft)));
        assertEquals("手动修改", store.get(principal, id).at("/draft/name").asText());
        assertEquals("pi", store.get(principal, id).at("/draft/runtime").asText());
        assertTrue(store.get(principal, id).at("/draft/deploymentId").isNull());
    }
}
