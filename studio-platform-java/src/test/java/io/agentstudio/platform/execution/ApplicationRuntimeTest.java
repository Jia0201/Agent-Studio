package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** A controlled gateway deliberately reports its global default on registration readback. */
class ApplicationRuntimeTest {
    @TempDir Path directory;
    final WorkspacePrincipal owner = new WorkspacePrincipal("tenant-a", "space-a", "user-a");
    final Map<String, ObjectNode> agents = new ConcurrentHashMap<>();
    final List<String> routes = new CopyOnWriteArrayList<>();
    volatile boolean ready = true;
    volatile boolean misroute;
    HttpServer gateway;
    ConfigurationStore store;
    ExecutionLinks links;
    ObjectNode definition;

    @BeforeEach
    void setup() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = db.getConnection()) {
            ProjectionFixture.install(connection);
        }
        var resources = JSON.readTree("""
                {"environmentId":"env-test","vaultIds":[],"models":[{"id":"controlled","revision":"1",
                "tenantId":"tenant-a","workspaceId":"space-a","configuration":{
                "baseUrl":"http://127.0.0.1:18107/v1","modelName":"controlled-model",
                "credentialRef":"CONTROLLED_MODEL_KEY"}}],"mcpBindings":[]}
                """);
        var scopes = JSON.readTree("""
                [{"tenantId":"tenant-a","workspaceId":"space-a","officialTenant":"default",
                "officialNamespace":"studio-tenant-a-space-a"}]
                """);
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/", this::serve);
        gateway.start();
        store = new ConfigurationStore(db);
        links = new ExecutionLinks(db, store, CompilerFixture.create(resources, directory),
                new OfficialServiceClient(URI.create("http://127.0.0.1:" + gateway.getAddress().getPort()),
                        "controlled-token", scopes));
        definition = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        var member = (ObjectNode) definition.at("/members/0");
        member.put("systemPrompt", "Help customers");
        member.putObject("model").put("id", "controlled").put("revision", "1");
    }

    @AfterEach
    void close() {
        if (gateway != null) gateway.stop(0);
    }

    @Test
    void pinsRegistrationAndChatPerRevisionRegardlessOfGatewayDefault() throws Exception {
        String id = store.save(owner, null, null, "legacy", definition).path("id").asText();
        var legacy = links.createSession(owner, id, 1, "chat1");
        assertEquals("agentscope-service-java-2.0.5", legacy.path("engine").asText());
        store.save(owner, id, 1L, "pi", definition.put("runtime", "pi"));
        var pi = links.createSession(owner, id, 2, "chat2");
        assertEquals("pi-agent-java-0.1.0", pi.path("engine").asText());
        store.save(owner, id, 2L, "adk", definition.put("runtime", "google-adk"));
        var adk = links.createSession(owner, id, 3, "chat3");
        assertEquals("google-adk-java-1.16.0", adk.path("engine").asText());
        assertEquals(pi, links.createSession(owner, id, 2, "chat2"));
        assertEquals(pi.path("engine"), links.createSession(owner, id, 2, "chat4").path("engine"));
        assertEquals(legacy, links.session(owner, legacy.path("id").asText()));
        assertEquals(List.of("register:agentscope", "chat:agentscope", "register:pi", "chat:pi",
                "register:google-adk", "chat:google-adk", "chat:pi"), routes);
    }

    @Test
    void rejectsUnavailableOrMisroutedSessionsAndNeverResubmitsAnUncertainChat() throws Exception {
        String id = store.save(owner, null, null, "pi", definition.put("runtime", "pi")).path("id").asText();
        ready = false;
        assertEquals("AGENT_RUNTIME_UNAVAILABLE",
                assertThrows(Failure.class, () -> links.createSession(owner, id, 1, "chat")).getMessage());
        assertTrue(routes.isEmpty());
        ready = true;
        misroute = true;
        assertEquals("AGENT_RUNTIME_MISMATCH",
                assertThrows(Failure.class, () -> links.createSession(owner, id, 1, "chat")).getMessage());
        assertThrows(Failure.class, () -> links.createSession(owner, id, 1, "chat"));
        assertEquals(List.of("register:pi", "chat:pi"), routes);
        assertThrows(Failure.class, () -> ApplicationRuntime.PI.verifyChat(JSON.createObjectNode()));
    }

    private void serve(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String route = exchange.getRequestHeaders().getFirst("X-Studio-Agent-Runtime");
        ObjectNode result = JSON.createObjectNode();
        int status = 200;
        if (path.equals("/api/v1/runtimes")) {
            var list = result.put("sessionIsolation", "off").putArray("runtimes");
            // This fixture represents the legacy unscoped directory, which publishes just one Pi engine.
            for (var runtime : java.util.List.of(ApplicationRuntime.AGENTSCOPE, ApplicationRuntime.PI,
                    ApplicationRuntime.GOOGLE_ADK))
                list.addObject().put("id", runtime.id).put("engineId", runtime.engine)
                        .put("enabled", true).put("available", ready);
        } else if (path.startsWith("/api/v1/agents/")) {
            var agent = agents.get(path.substring("/api/v1/agents/".length()));
            if (agent == null) status = 404;
            else {
                result = agent.deepCopy();
                ((ObjectNode) result.path("agent")).put("runtime", "agentscope")
                        .put("engine", ApplicationRuntime.AGENTSCOPE.engine);
            }
        } else if (path.equals("/api/v1/agents") || path.equals("/api/v1/chats")) {
            var input = JSON.readTree(exchange.getRequestBody());
            var target = result.putObject(path.endsWith("agents") ? "agent" : "chat");
            if (path.endsWith("agents")) {
                routes.add("register:" + route);
                for (String key : List.of("tenant", "namespace", "id", "agentKey"))
                    target.set(key, input.path(key));
                target.put("status", "active");
                result.set("definition", ((ObjectNode) input.path("definition")).put("version", 1));
                agents.put(target.path("id").asText(), result);
            } else {
                routes.add("chat:" + route);
                String id = UUID.randomUUID().toString();
                target.put("id", id).put("sessionId", id).put("runtimeSessionId", id)
                        .put("agentId", input.path("agentId").asText());
                if (misroute) route = "agentscope";
            }
            // Original AgentScope endpoints don't echo the optional runtime fields.
            if ("pi".equals(route)) target.put("runtime", route).put("engine", "pi-agent-java-0.1.0");
            if ("google-adk".equals(route))
                target.put("runtime", route).put("engine", "google-adk-java-1.16.0");
        } else status = 404;
        byte[] response = JSON.writeValueAsBytes(result);
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
        exchange.close();
    }
}
