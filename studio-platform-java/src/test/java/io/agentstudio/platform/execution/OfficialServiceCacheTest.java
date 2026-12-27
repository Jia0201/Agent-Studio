package io.agentstudio.platform.execution;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.CompiledTeamDefinition;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class OfficialServiceCacheTest {
    @Test
    void permanentStripesRemainBoundedAndExcludeSameKeyUnderChurn() throws Exception {
        var locks = new RuntimePreparationState.Locks(128);
        var first = locks.forKey("same-request");
        var identities = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (int i = 0; i < 100_000; i++) identities.add(locks.forKey("guest-" + i));
        assertEquals(128, locks.size());
        assertEquals(128, identities.size());
        assertSame(first, locks.forKey("same-request"));
        int[] total = {0};
        var executor = Executors.newFixedThreadPool(8);
        try {
            var tasks = new ArrayList<Callable<Void>>();
            for (int i = 0; i < 32; i++)
                tasks.add(
                        () -> {
                            for (int j = 0; j < 1000; j++) {
                                locks.forKey(UUID.randomUUID().toString());
                                synchronized (locks.forKey("same-request")) {
                                    total[0]++;
                                }
                            }
                            return null;
                        });
            for (var future : executor.invokeAll(tasks)) future.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(32_000, total[0]);
        assertSame(first, locks.forKey("same-request"));
    }

    @Test
    void completedCacheUsesLruAndHasHardConcurrentCapacity() throws Exception {
        var cache = new RuntimePreparationState.Cache<Integer>(2);
        cache.put("a", 1);
        cache.put("b", 2);
        assertEquals(1, cache.get("a"));
        cache.put("c", 3);
        assertNull(cache.get("b"));
        assertEquals(1, cache.get("a"));
        assertEquals(3, cache.get("c"));
        var executor = Executors.newFixedThreadPool(8);
        try {
            var tasks = new ArrayList<Callable<Void>>();
            for (int i = 0; i < 64; i++) {
                int id = i;
                tasks.add(
                        () -> {
                            for (int j = 0; j < 100; j++) {
                                cache.put(id + "/" + j, j);
                                assertTrue(cache.size() <= 2);
                                cache.get("a");
                            }
                            return null;
                        });
            }
            for (var future : executor.invokeAll(tasks)) future.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
        assertEquals(2, cache.size());
    }

    @Test
    void concurrentColdPreparationOnlyProvisionsAndStagesOnce() throws Exception {
        var executor = Executors.newFixedThreadPool(8);
        try (var fixture = new OfficialFixture()) {
            var client = fixture.client();
            var actor = actor("guest");
            var tasks = new ArrayList<Callable<JsonNode>>();
            for (int i = 0; i < 8; i++) {
                int id = i;
                tasks.add(
                        () -> client.request(actor, "POST", "/api/v1/agents", body("agent-" + id)));
            }
            var workspaces = new HashSet<String>();
            for (var future : executor.invokeAll(tasks))
                workspaces.add(
                        future.get(15, TimeUnit.SECONDS).at("/definition/workspaceId").asText());
            assertEquals(1, fixture.namespaceCreates.get());
            assertEquals(1, fixture.workspaceCreates.get());
            assertEquals(1, workspaces.size());
            assertEquals(1, client.stagedDefinitionCacheSize());
            assertEquals(1, client.provisionedNamespaceCacheSize());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void evictionRechecksExternalAuthorityAndNeverMutatesExistingAgentBinding() throws Exception {
        try (var fixture = new OfficialFixture()) {
            var client = fixture.client();
            var first = client.request(actor("a"), "POST", "/api/v1/agents", body("original"));
            for (String guest : List.of("b", "c"))
                client.request(actor(guest), "POST", "/api/v1/agents", body(guest));
            assertEquals(2, client.stagedDefinitionCacheSize());
            assertEquals(2, client.provisionedNamespaceCacheSize());
            int gets = fixture.namespaceGets.get();
            var existing = client.request(actor("a"), "GET", "/api/v1/agents/original", null);
            assertEquals(first, existing);
            assertEquals(gets + 1, fixture.namespaceGets.get());
            assertEquals(3, fixture.namespaceCreates.get());
            // Only a NEW unregistered agent needs staging after eviction. Existing agents use their
            // official pinned workspace.
            var newAgent = client.request(actor("a"), "POST", "/api/v1/agents", body("new-agent"));
            assertNotEquals(
                    first.at("/definition/workspaceId"), newAgent.at("/definition/workspaceId"));
            assertEquals(first, client.request(actor("a"), "GET", "/api/v1/agents/original", null));
            assertEquals(2, client.stagedDefinitionCacheSize());
            assertEquals(2, client.provisionedNamespaceCacheSize());
        }
    }

    @Test
    void failedWorkspacePublicationIsNotCachedOrAutomaticallyRetried() throws Exception {
        try (var fixture = new OfficialFixture()) {
            fixture.failPublication.set(true);
            var client = fixture.client();
            assertEquals(
                    "OFFICIAL_SERVICE_HTTP_503",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () ->
                                            client.request(
                                                    actor("a"),
                                                    "POST",
                                                    "/api/v1/agents",
                                                    body("first")))
                            .getMessage());
            assertEquals(0, client.stagedDefinitionCacheSize());
            assertEquals(1, fixture.workspaceCreates.get());
            assertTrue(fixture.agents.isEmpty());
            client.request(actor("a"), "POST", "/api/v1/agents", body("first"));
            assertEquals(2, fixture.workspaceCreates.get());
            assertEquals(1, client.stagedDefinitionCacheSize());
            assertEquals(1, fixture.agents.size());
        }
    }

    @Test
    void stagesCompletionChecksOnlyForExecutionAgents() throws Exception {
        try (var fixture = new OfficialFixture()) {
            var endpoint = URI.create("http://127.0.0.1:" + fixture.server.getAddress().getPort());
            var client = new OfficialServiceClient(endpoint, "controlled", ConfigurationStore.JSON.createArrayNode(),
                    2, new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution")))
                    .dynamicScopes("default");
            var request = body("delivery");
            var files = (ObjectNode) request.at("/definition/definitionFiles");
            var policy = ConfigurationStore.JSON.createObjectNode();
            policy.putArray("files").add("report.csv");
            files.put(CompiledTeamDefinition.COMPLETION, policy.toString());
            client.request(actor("a"), "POST", "/api/v1/agents", request);
            assertEquals(policy.toString(), fixture.staged.get(CompiledTeamDefinition.COMPLETION));
            var unscoped = fixture.client();
            assertThrows(ConfigurationStore.Failure.class,
                    () -> unscoped.request(actor("a"), "POST", "/api/v1/agents", request));
            files.put(CompiledTeamDefinition.COMPLETION, policy + " {}");
            assertThrows(ConfigurationStore.Failure.class,
                    () -> client.request(actor("a"), "POST", "/api/v1/agents", request));
            assertEquals(1, fixture.workspaceCreates.get());
        }
    }

    private static WorkspacePrincipal actor(String user) {
        return new WorkspacePrincipal("tenant", "space", user);
    }

    private static JsonNode body(String key) {
        var body = ConfigurationStore.JSON.createObjectNode().put("agentKey", key);
        var definition = body.putObject("definition");
        definition.put("name", "Controlled Agent").put("system", "Use fixed instructions");
        definition.putArray("tools");
        definition.putArray("mcpServers");
        definition.putArray("skills");
        definition
                .putObject("definitionFiles")
                .put("skills/order/SKILL.md", "# Fixed order instructions");
        return body;
    }

    private static final class OfficialFixture implements AutoCloseable {
        final HttpServer server;
        final ExecutorService executor = Executors.newFixedThreadPool(8);
        final Set<String> namespaces = ConcurrentHashMap.newKeySet();
        final Map<String, JsonNode> agents = new ConcurrentHashMap<>();
        final Map<String, String> staged = new ConcurrentHashMap<>();
        final AtomicInteger namespaceCreates = new AtomicInteger(),
                namespaceGets = new AtomicInteger(),
                workspaceCreates = new AtomicInteger();
        final AtomicBoolean failPublication = new AtomicBoolean();

        OfficialFixture() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext(
                    "/",
                    exchange -> {
                        try {
                            String path = exchange.getRequestURI().getPath().replaceFirst("^/internal/isolated/", "/"),
                                    method = exchange.getRequestMethod();
                            var input = ConfigurationStore.JSON.readTree(exchange.getRequestBody());
                            int status = 200;
                            JsonNode output =
                                    ConfigurationStore.JSON.createObjectNode().put("ok", true);
                            if (path.startsWith("/api/v1/namespaces/")) {
                                namespaceGets.incrementAndGet();
                                if (!namespaces.contains(path.substring(path.lastIndexOf('/') + 1)))
                                    status = 404;
                            } else if (path.equals("/api/v1/namespaces")) {
                                namespaceCreates.incrementAndGet();
                                if (!namespaces.add(input.path("name").asText())) status = 409;
                            } else if (path.equals("/api/workspaces")) {
                                output =
                                        ConfigurationStore.JSON
                                                .createObjectNode()
                                                .put(
                                                        "id",
                                                        "workspace_"
                                                                + workspaceCreates
                                                                        .incrementAndGet());
                            } else if (path.endsWith("/file") && method.equals("PUT")) {
                                staged.put(input.path("path").asText(), input.path("content").asText());
                            } else if (path.endsWith("/publish")) {
                                if (failPublication.compareAndSet(true, false)) status = 503;
                                else
                                    output =
                                            ConfigurationStore.JSON
                                                    .createObjectNode()
                                                    .put("version", 1)
                                                    .put("digest", "fixed-digest");
                            } else if (path.equals("/api/v1/agents") && method.equals("POST")) {
                                agents.put(input.path("agentKey").asText(), input);
                                output = input;
                            } else if (path.startsWith("/api/v1/agents/")) {
                                output = agents.get(path.substring(path.lastIndexOf('/') + 1));
                                if (output == null) {
                                    status = 404;
                                    output = ConfigurationStore.JSON.createObjectNode();
                                }
                            }
                            byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(output);
                            exchange.sendResponseHeaders(status, bytes.length);
                            exchange.getResponseBody().write(bytes);
                        } finally {
                            exchange.close();
                        }
                    });
            server.start();
        }

        OfficialServiceClient client() {
            return new OfficialServiceClient(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                            "controlled",
                            ConfigurationStore.JSON.createArrayNode(),
                            2)
                    .dynamicScopes("default");
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
