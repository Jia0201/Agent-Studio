package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.agent.runtime.support.SkillCatalogSupport;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class SkillPathToolTest {
    private static final String TOOL = "studio_skill_orders";
    private static final String VERSION = UUID.randomUUID().toString();
    private static final String OWNER = "tenant/space/user";
    private static final String SESSION = "exec_" + UUID.randomUUID().toString().replace("-", "");

    private static ObjectNode binding() {
        return JSON.createObjectNode().put("memberKey", "main").put("name", TOOL).put("description", "Orders")
                .put("resourceVersionId", VERSION).put("packageHash", "a".repeat(64));
    }

    private static RuntimeAgentSpec spec(ObjectNode pin) {
        return new RuntimeAgentSpec("agent", "tenant", "space", "main", "Test", "model", "Stay scoped", 4, "",
                List.of(new RuntimeAgentSpec.SkillSpec("id", "orders", "1")), List.of(),
                Map.of("studio/skill-scripts.json", JSON.createArrayNode().add(pin).toString(),
                        "skills/orders/SKILL.md", "Use scripts/first.py or scripts/second.py when necessary."), null);
    }

    private static SessionPermissions permissions(int port) {
        var node = new SessionNode(Map.of("STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1:" + port,
                "STUDIO_SKILL_SANDBOX_ENABLED", "true", "STUDIO_SKILL_EXECUTION_TOKEN", UUID.randomUUID().toString()),
                "127.0.0.1");
        return new SessionPermissions(null, new StudioMcpToolClient("http://127.0.0.1:1"), Set.of(), node);
    }

    private static String invoke(SessionPermissions permissions, RuntimeAgentSpec spec, String name, JsonNode args)
            throws Exception {
        return permissions.invoke(permissions.catalog(spec), spec, OWNER, SESSION, UUID.randomUUID().toString(),
                new ToolCall("call", name, args.toString()), args, new SessionCall(), new TurnFiles(OWNER, SESSION, null));
    }

    @Test void skillBuilderCanReadItsPackagedGuidesButNoWorkspaceSkillOrScript() throws Exception {
        Path root = Path.of("studio-platform-java/src/main/resources/builtin-skills/skill-builder");
        if (!Files.isDirectory(root)) root = Path.of("..").resolve(root);
        var references = Map.of("skill-creator", "references/skill-package.md",
                "verification-before-completion", "references/sandbox-checks.md");
        var files = new HashMap<String, String>();
        for (var entry : references.entrySet()) {
            for (String path : List.of("SKILL.md", entry.getValue())) {
                String key = entry.getKey() + "/" + path;
                files.put("skills/" + key, Files.readString(root.resolve(key)));
            }
        }
        // Even an extra package accidentally present in the workspace must remain inaccessible.
        files.put("skills/user-skill/SKILL.md", "private");
        var spec = new RuntimeAgentSpec("agent", "tenant", "space", "main", "Skill 创建助手", "model",
                "Read only", 8, "", references.keySet().stream()
                        .map(name -> new RuntimeAgentSpec.SkillSpec(name, name, "1")).toList(),
                List.of(), files, null);
        var permissions = permissions(1);
        assertTrue(permissions.catalog(spec).scripts().isEmpty());
        String reader = SkillCatalogSupport.LOAD_SKILL_TOOL_NAME;
        for (var entry : references.entrySet()) {
            var args = JSON.createObjectNode().put("skill_name", entry.getKey());
            assertTrue(invoke(permissions, spec, reader, args).contains("name: " + entry.getKey()));
            args.put("path", entry.getValue());
            assertEquals(files.get("skills/" + entry.getKey() + "/" + entry.getValue()),
                    invoke(permissions, spec, reader, args));
        }
        var other = JSON.createObjectNode().put("skill_name", "user-skill");
        assertThrows(SecurityException.class, () -> invoke(permissions, spec, reader, other));
        assertThrows(SecurityException.class, () -> invoke(permissions, spec, TOOL, JSON.createObjectNode()));
    }

    @Test void onlyMissingAttachmentsOfGrantedSkillsAreRecoverable() throws Exception {
        var permissions = permissions(1);
        var spec = spec(binding().put("selectPath", true));
        var reader = SkillCatalogSupport.LOAD_SKILL_TOOL_NAME;
        var args = JSON.createObjectNode().put("skill_name", "orders").put("path", "references/unlisted.md");
        var missing = assertThrowsExactly(SkillCatalogSupport.MissingAttachment.class,
                () -> invoke(permissions, spec, reader, args));
        assertFalse(missing.getMessage().contains("unlisted.md"));
        assertThrows(SecurityException.class, () -> invoke(permissions, spec, reader,
                args.deepCopy().put("skill_name", "unapproved")));
        for (String path : List.of("../orders/SKILL.md", "/etc/passwd", ".hidden", "dir\\file", "a//b"))
            assertThrowsExactly(IllegalArgumentException.class, () -> invoke(permissions, spec, reader,
                    args.deepCopy().put("path", path)));
    }

    @Test void grantsRequireAnExplicitTrueAndOnlyTheDefinedFields() throws Exception {
        var permissions = permissions(1);
        for (var invalid : List.of(binding().put("selectPath", false), binding().put("selectPath", "true"),
                binding().put("extra", true), binding().put("selectPath", true).put("path", "scripts/first.py")))
            assertThrows(SecurityException.class, () -> permissions.catalog(spec(invalid)));
        var selected = spec(binding().put("selectPath", true));
        var schema = permissions.catalog(selected).tools().stream().filter(t -> t.name().equals(TOOL))
                .findFirst().orElseThrow().parametersSchema();
        assertEquals(JSON.createArrayNode().add("path").add("input"), schema.get("required"));
        assertFalse(schema.get("additionalProperties").booleanValue());
        var args = JSON.createObjectNode().put("path", "scripts/first.py");
        args.putObject("input");
        for (var invalid : List.of(args.deepCopy().put("path", "../other.py"), args.deepCopy().put("path", "/main.py"),
                args.deepCopy().put("input", "text"), args.deepCopy().put("memberKey", "other"), JSON.createObjectNode()))
            assertThrows(SecurityException.class, () -> invoke(permissions, selected, TOOL, invalid));
    }

    @Test void readingNeverExecutesAndSelectionPreservesThePinnedVersionAndOriginalInput() throws Exception {
        var received = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/agent-skills/execute", exchange -> {
            try (exchange) {
                received.add(JSON.readTree(exchange.getRequestBody()));
                byte[] response = JSON.writeValueAsBytes(Map.of("output", "done"));
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var permissions = permissions(server.getAddress().getPort());
            var selected = spec(binding().put("selectPath", true));
            assertTrue(invoke(permissions, selected, SkillCatalogSupport.LOAD_SKILL_TOOL_NAME,
                    JSON.createObjectNode().put("skill_name", "orders")).contains("scripts/second.py"));
            assertTrue(received.isEmpty());
            var args = JSON.createObjectNode().put("path", "scripts/second.py");
            args.putObject("input").put("order", "123");
            assertEquals("done", invoke(permissions, selected, TOOL, args));
            var request = received.get(0);
            assertEquals(VERSION, request.get("resourceVersionId").textValue());
            assertEquals("main", request.get("memberKey").textValue());
            assertFalse(request.has("selectPath"));
            assertEquals(args, request.get("input"));
            var fixed = JSON.createObjectNode().put("path", "ordinary business data").put("order", "123");
            assertEquals("done", invoke(permissions, spec(binding()), TOOL, fixed));
            assertEquals(fixed, received.get(1).get("input"));
        } finally {
            server.stop(0);
        }
    }
}
