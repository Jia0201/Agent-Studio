package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.model.DebugCapture;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.time.Instant;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RegisteredModelPinsTest {
    private static final String ENDPOINT = "http://127.0.0.1:18107/v1";

    private static String add(ObjectNode pins, String name) throws Exception {
        var model = JSON.createObjectNode().put("baseUrl", ENDPOINT).put("modelName", name)
                .put("credentialRef", "FIXTURE");
        if ("root".equals(name)) model.put("contextWindow", 131072);
        if ("child".equals(name)) model.put("contextWindow", 8192);
        String raw = model.toString();
        var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        pins.put(hash, raw);
        return "studio:" + hash;
    }

    @Test void membersUseRootPinsAndIgnoreRetiredRoleModels() throws Exception {
        var definition = JSON.createObjectNode();
        var pins = definition.putObject("_studioModelPins");
        String root = add(pins, "root"), child = add(pins, "child");
        String decision = "studio:" + "e".repeat(64), orchestration = "studio:" + "d".repeat(64);
        var roles = JSON.createObjectNode().put("version", 1).put("entryMemberKey", "leader")
                .put("collaboration", "teams").put("decisionType", "llm").put("decisionModel", decision)
                .put("orchestrationModel", orchestration).put("mode", "plan").put("timeoutMs", 5000).put("steps", 2);
        var team = JSON.createObjectNode().put("schemaVersion", "studio-fixed-team/1").put("entryMemberKey", "leader");
        var members = team.putArray("members");
        var leader = members.addObject().put("key", "leader");
        leader.putArray("allowTargets").add("worker");
        leader.putObject("definition").put("model", root);
        var worker = members.addObject().put("key", "worker");
        worker.putArray("allowTargets");
        worker.putObject("definition").put("model", child).put("system", "worker prompt").put("maxIters", 3)
                .putObject("definitionFiles");
        var spec = new RuntimeAgentSpec("agent", "t", "n", "agent", "Agent", root, "leader prompt", 3, "",
                List.of(), List.of(), Map.of(TeamBinding.FILE, roles.toString(), "studio/fixed-team.json", team.toString()),
                definition);
        var resolver = new PinnedModelResolver(Set.of(ENDPOINT), key -> switch (key) {
            case "STUDIO_MODEL_APPROVED_FIXTURE_ENDPOINT" -> ENDPOINT;
            case "STUDIO_MODEL_UPSTREAM_FIXTURE" -> UUID.randomUUID().toString();
            default -> throw new AssertionError("Unexpected broker or environment lookup");
        });
        var permissions = new SessionPermissions(resolver, null, Set.of(ENDPOINT), new SessionNode(Map.of(), "127.0.0.1"));
        var binding = permissions.validate(spec);
        var member = binding.members().get("worker");
        assertEquals("worker prompt", member.systemPrompt());
        assertSame(pins, SessionPermissions.modelPins(member));
        assertEquals(2, pins.size());
        for (var kind : RuntimeKind.values()) {
            for (var selected : List.of(spec, member)) {
                var chat = new RuntimeChatSession("chat", "session", "runtime", selected.id(), "tenant", "ns", "test",
                        kind, Instant.now(), kind.engineId());
                var session = new IsolatedRuntimeState.Session("owner", selected, chat, null);
                session.catalog = new SessionPermissions.Catalog(List.of(), Map.of(), Map.of(), Map.of());
                var init = session.initialization(permissions, kind == RuntimeKind.PI, true, true);
                if (kind == RuntimeKind.GOOGLE_ADK) assertFalse(init.has("contextWindow"));
                else assertEquals(selected == spec ? 131072 : 8192, init.path("contextWindow").asInt());
            }
            assertEquals("child", resolver.resolveForSession(member.modelId(), kind, SessionPermissions.modelPins(member)).modelName());
            assertEquals("root", resolver.resolveForSession(root, kind, pins).modelName());
        }
        assertFalse(IsolatedRuntimeEngine.receipt(spec).has("_studioModelPins"));
        assertFalse(IsolatedRuntimeEngine.receipt(member).has("_studioModelPins"));
        var event = JSON.createObjectNode();
        var debug = new DebugCapture(true, false);
        debug.field(event, "input", definition);
        debug.field(event, "output", definition.toString());
        assertFalse(event.toString().contains("_studioModelPins"));
        assertFalse(event.toString().contains(ENDPOINT));
        assertSame(pins, SessionPermissions.modelPins(spec));
    }
}
