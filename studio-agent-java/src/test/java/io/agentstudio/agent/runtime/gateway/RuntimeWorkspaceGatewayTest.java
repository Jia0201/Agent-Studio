package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.agentscope.AgentScopeProxyEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

class RuntimeWorkspaceGatewayTest {
    private static final String CONTROL = "test-control-".repeat(3);
    private static final String SCOPE = "?tenant=default&namespace=private";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private URI base;

    @Test
    void explicitAgentScopeCannotResolveToLocalMetadataWhileTheServiceIsDown() throws Exception {
        try (var registry = new RuntimeRegistry(RuntimeKind.AGENTSCOPE, Set.of(RuntimeKind.AGENTSCOPE),
                List.of(new AgentScopeProxyEngine(null, null, "", "")))) {
            var agent = new RuntimeAgentSpec("agent", "default", "private", "key", "test", "model",
                    "prompt", 1, "", List.of(), List.of(), Map.of(), JSON.createObjectNode());
            assertThrows(IllegalStateException.class,
                    () -> registry.registerAgent("default", "private", agent, "agentscope"));
            assertNull(registry.findAgentSpec("default", "private", "agent"));
        }
    }

    private HttpResponse<String> request(String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + CONTROL)
                .header("X-Studio-Agent-Runtime", "agentscope")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void usesTheOfficialWorkspaceRevisionAndReturnsTheVerifiedChatScope() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var cp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cp.createContext("/", exchange -> {
            var path = exchange.getRequestURI().getPath();
            calls.add(exchange.getRequestURI().toString());
            var in = JSON.readTree(exchange.getRequestBody());
            var out = JSON.createObjectNode();
            int status = 200;
            if (!"Bearer upstream-test".equals(exchange.getRequestHeaders().getFirst("Authorization")))
                status = 401;
            else if (path.equals("/api/workspaces")) out.put("id", "official");
            else if (path.equals("/api/workspaces/official/file")) out.put("ok", true);
            else if (path.equals("/api/workspaces/official/publish"))
                out.put("version", 7).put("digest", "official-digest");
            else if (path.equals("/api/v1/agents")) {
                if (!"official".equals(in.at("/definition/workspaceId").asText())
                        || in.at("/definition/workspaceBinding/version").asInt() != 7
                        || !"official-digest".equals(in.at("/definition/workspaceBinding/digest").asText()))
                    status = 400;
                out.set("agent", in);
                out.set("definition", in.path("definition"));
            } else if (path.equals("/api/v1/chats"))
                out.putObject("chat").put("id", "chat").put("sessionId", "session")
                        .put("runtimeSessionId", "sess_1").put("agentId", "agent")
                        .put("tenant", "default").put("namespace", "private");
            else status = 404;
            var result = JSON.writeValueAsBytes(out);
            exchange.sendResponseHeaders(status, result.length);
            exchange.getResponseBody().write(result);
            exchange.close();
        });
        cp.start();
        try (var registry = new RuntimeRegistry(RuntimeKind.AGENTSCOPE, Set.of(RuntimeKind.AGENTSCOPE),
                List.of(new AgentScopeProxyEngine(URI.create("http://127.0.0.1:" + cp.getAddress().getPort()),
                        null, "upstream-test", "")));
             var server = new MultiRuntimeHttpServer("127.0.0.1", 0, registry,
                     RuntimeAccess.load("127.0.0.1", Map.of("STUDIO_AGENT_RUNTIME_TOKEN", CONTROL,
                             "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", "test-internal-".repeat(3))))) {
            server.start();
            base = URI.create("http://127.0.0.1:" + server.port());
            assertEquals(403, request("POST", "/api/workspaces", "{}").statusCode());
            var workspace = request("POST", "/api/workspaces" + SCOPE, "{}");
            assertEquals("official", JSON.readTree(workspace.body()).path("id").asText());
            String path = "/api/workspaces/official/";
            assertEquals(400, request("PUT", path + "file?tenant=other&namespace=private", "{}").statusCode());
            assertEquals(200, request("PUT", path + "file" + SCOPE,
                    "{\"path\":\"AGENTS.md\",\"content\":\"test\"}").statusCode());
            assertEquals(200, request("POST", path + "publish" + SCOPE, "{}").statusCode());
            String input = """
                    {"id":"agent","agentKey":"example","definition":{"workspaceId":"official",
                    "workspaceBinding":{"version":7,"digest":"official-digest"}}}
                    """;
            assertEquals(400, request("POST", "/api/v1/agents" + SCOPE,
                    input.replace("official-digest", "unexpected")).statusCode());
            assertEquals(201, request("POST", "/api/v1/agents" + SCOPE, input).statusCode());
            var result = request("POST", "/api/v1/chats" + SCOPE, "{\"agentId\":\"agent\"}");
            var chat = JSON.readTree(result.body()).path("chat");
            assertEquals("default", chat.path("tenant").asText());
            assertEquals("private", chat.path("namespace").asText());
            assertEquals("agentscope", chat.path("runtime").asText());
            assertEquals(List.of("/api/workspaces" + SCOPE, path + "file" + SCOPE, path + "publish" + SCOPE,
                    "/api/v1/agents" + SCOPE, "/api/v1/chats" + SCOPE), calls);
        } finally {
            cp.stop(0);
        }
    }
}
