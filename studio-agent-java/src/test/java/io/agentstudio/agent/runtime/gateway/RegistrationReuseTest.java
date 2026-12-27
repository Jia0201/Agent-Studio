package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RegistrationReuseTest {
    private static final String OWNER = "tenant/space/publisher";
    private static final String CONSUMER = "tenant/space/reader";
    private static final String MODEL = "studio:" + "a".repeat(64);

    private RuntimeRegistry registry() {
        var node = new SessionNode(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"), "127.0.0.1");
        var permissions = new SessionPermissions(PinnedModelResolver.isolated(MODEL), null, Set.of(), node);
        return new RuntimeRegistry(RuntimeKind.AGENTSCOPE, Set.of(RuntimeKind.AGENTSCOPE, RuntimeKind.PI),
                List.of(new IsolatedRuntimeEngine(RuntimeKind.AGENTSCOPE, node, permissions),
                        new IsolatedRuntimeEngine(RuntimeKind.PI, node, permissions)));
    }

    private RuntimeAgentSpec spec(String id, String key, String workspace) {
        return new RuntimeAgentSpec(id, "official", "publisher", key, "Published", MODEL, "Answer", 4,
                workspace, List.of(), List.of(), Map.of("SKILL.md", "fixed"), SessionNode.JSON.createObjectNode());
    }

    private ObjectNode register(RuntimeRegistry registry, RuntimeAgentSpec spec) throws Exception {
        var receipt = registry.registerAgent("official", "publisher", spec, "agentscope", OWNER);
        String ref = receipt.path("registrationRef").textValue();
        assertNotNull(ref);
        assertTrue(ref.equals(registry.registrationRef("official", "publisher", spec.id(), OWNER)));
        assertNull(registry.registrationRef("official", "publisher", spec.id(), CONSUMER));
        return SessionNode.JSON.createObjectNode().put("registrationNamespace", "publisher")
                .put("registrationEpoch", registry.registrationEpoch()).put("registrationRef", ref);
    }

    @Test void reusesOnlyTheFrozenDefinitionAndKeepsEachSessionPrivate() throws Exception {
        try (var registry = registry()) {
            var workspace = registry.createWorkspace("official", "publisher", OWNER);
            var published = spec("agent", "studio-gateway-release", workspace);
            var grant = register(registry, published);
            assertTrue(grant.equals(register(registry, published)));
            assertThrows(IllegalArgumentException.class, () -> register(registry, spec("agent", "changed", workspace)));
            var first = registry.createChat("official", "reader", "agent", "A", "agentscope", CONSUMER, grant);
            var second = registry.createChat("official", "reader", "agent", "B", "agentscope", CONSUMER, grant);
            var engine = (IsolatedRuntimeEngine) registry.engine(RuntimeKind.AGENTSCOPE);
            assertNotEquals(first.sessionId(), second.sessionId());
            assertTrue(engine.owns(first, CONSUMER));
            assertFalse(engine.owns(first, OWNER));
            assertEquals("reader", first.namespace());
            assertEquals("reader", registry.sessionSpec(first).namespace());
            assertSame(published.rawDefinition(), registry.sessionSpec(first).rawDefinition());
            assertEquals(published.definitionFiles(), registry.sessionSpec(first).definitionFiles());
            assertFalse(registry.sessionSpec(first).rawDefinition().has("registrationRef"));
            assertSame(published, registry.findAgentSpec("official", "publisher", "agent"));
            assertNull(registry.findAgentSpec("official", "reader", "agent"));
            assertThrows(IllegalArgumentException.class, () -> registry.checkWorkspace("official", "publisher", workspace, CONSUMER));
            assertThrows(IllegalArgumentException.class, () ->
                    registry.createChat("official", "reader", "agent", "", "agentscope", CONSUMER));
            var original = registry.createChat("official", "publisher", "agent", "", "agentscope", OWNER);
            assertSame(published, registry.sessionSpec(original));
        }
    }

    @Test void registrationLookupReturnsOnlyTheOwnersReferenceAndEpoch() throws Exception {
        String token = UUID.randomUUID().toString();
        var access = RuntimeAccess.load("127.0.0.1", Map.of("STUDIO_AGENT_RUNTIME_TOKEN", token,
                "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", UUID.randomUUID().toString()));
        try (var registry = registry();
             var server = new MultiRuntimeHttpServer("127.0.0.1", 0, registry, access)) {
            var grant = register(registry, spec("agent", "studio-release", ""));
            server.start();
            var http = HttpClient.newHttpClient();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                    + "/internal/isolated/api/v1/agents/agent?tenant=official&namespace=publisher&registrationOnly=true"))
                    .header("Authorization", "Bearer " + token);
            var response = http.send(request.setHeader("X-Studio-Owner", OWNER).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            var result = SessionNode.JSON.readTree(response.body());
            assertFalse(result.has("definition"));
            assertTrue(grant.get("registrationRef").equals(result.get("registrationRef")));
            assertEquals(registry.registrationEpoch(), result.path("registrationEpoch").asText());
            assertEquals(404, http.send(request.setHeader("X-Studio-Owner", CONSUMER).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    @Test void scopedCreationKeyPreventsDuplicateChatsWithoutChangingOrdinaryCreation() throws Exception {
        try (var registry = registry()) {
            var grant = register(registry, spec("agent", "studio-release", ""));
            grant.put("creationKey", "a".repeat(64));
            var first = registry.createChat("official", "reader", "agent", "A", "agentscope", CONSUMER, grant);
            assertTrue(first.sessionId().matches("exec_[0-9a-f]{32}"));
            assertThrows(RuntimeRegistry.DuplicateChat.class, () -> registry.createChat(
                    "official", "reader", "agent", "A", "agentscope", CONSUMER, grant));
            assertSame(first, registry.sessionByChatId(first.chatId()));
            grant.put("creationKey", "invalid");
            assertThrows(IllegalArgumentException.class, () -> registry.createChat(
                    "official", "reader", "agent", "A", "agentscope", CONSUMER, grant));
        }
    }

    @Test void requiresMatchingRegistrationEpochOwnerScopeAndRuntimeAndExcludesBuilders() throws Exception {
        try (var registry = registry()) {
            var grant = register(registry, spec("agent", "studio-release", ""));
            var builder = spec("builder", "studio-builder-" + "a".repeat(64), "");
            assertFalse(registry.registerAgent("official", "publisher", builder, "agentscope", OWNER).has("registrationRef"));
            assertNull(registry.registrationRef("official", "publisher", "builder", OWNER));
            for (var field : List.of("registrationNamespace", "registrationRef", "registrationEpoch")) {
                var missing = grant.deepCopy();
                missing.remove(field);
                var invalid = grant.deepCopy().put(field, UUID.randomUUID().toString());
                for (var denied : List.of(missing, invalid)) {
                    assertThrows(IllegalArgumentException.class, () ->
                            registry.createChat("official", "reader", "agent", "", "agentscope", CONSUMER, denied));
                }
            }
            for (var owner : List.of(OWNER, "other/space/reader", "tenant/space2/reader")) {
                assertThrows(IllegalArgumentException.class, () ->
                        registry.createChat("official", "reader", "agent", "", "agentscope", owner, grant));
            }
            assertThrows(IllegalArgumentException.class, () ->
                    registry.createChat("other", "reader", "agent", "", "agentscope", CONSUMER, grant));
            assertThrows(IllegalArgumentException.class, () ->
                    registry.createChat("official", "reader", "builder", "", "agentscope", CONSUMER, grant));
            assertThrows(IllegalArgumentException.class, () ->
                    registry.createChat("official", "reader", "agent", "", "pi", CONSUMER, grant));
        }
    }
}
