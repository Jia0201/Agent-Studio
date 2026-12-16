package io.agentstudio.platform.execution;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.net.*;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import javax.sql.DataSource;

/** Controlled CP protocol + real H2 receipts, not a Live official Service acceptance test. */
public class OfficialMemoryProjectionTest {
    JdbcDataSource raw;
    DataSource data;
    public HttpServer upstream;
    OfficialServiceClient official;
    OfficialMemoryProjection projection;
    final WorkspacePrincipal alice = new WorkspacePrincipal("tenant", "space", "consumer-a");
    final WorkspacePrincipal bob = new WorkspacePrincipal("tenant", "space", "consumer-b");
    final String agent = UUID.randomUUID().toString();
    final Map<String, ObjectNode> stores = new ConcurrentHashMap<>();
    public final Map<String, ObjectNode> documents = new ConcurrentHashMap<>();
    public final Map<String, JsonNode> agents = new ConcurrentHashMap<>();
    final List<Map.Entry<String, JsonNode>> requests = new CopyOnWriteArrayList<>();
    public final AtomicInteger creates = new AtomicInteger(),
            writes = new AtomicInteger(),
            connections = new AtomicInteger();
    final AtomicBoolean heldConnectionDuringHttp = new AtomicBoolean();
    String createFailure = "", writeFailure = "";
    boolean wrongOwner;
    String createdIdOverride;

    public @BeforeEach void setup() throws Exception {
        raw = new JdbcDataSource();
        raw.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var c = raw.getConnection()) {
            ProjectionFixture.install(c);
        }
        data =
                (DataSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {DataSource.class},
                                (p, m, a) -> {
                                    try {
                                        Object value = m.invoke(raw, a);
                                        if (!(value instanceof Connection connection)) return value;
                                        connections.incrementAndGet();
                                        var closed = new AtomicBoolean();
                                        return java.lang.reflect.Proxy.newProxyInstance(
                                                getClass().getClassLoader(),
                                                new Class<?>[] {Connection.class},
                                                (cp, cm, ca) -> {
                                                    try {
                                                        return cm.invoke(connection, ca);
                                                    } catch (
                                                            java.lang.reflect
                                                                            .InvocationTargetException
                                                                    failure) {
                                                        throw failure.getCause();
                                                    } finally {
                                                        if (cm.getName().equals("close")
                                                                && closed.compareAndSet(
                                                                        false, true))
                                                            connections.decrementAndGet();
                                                    }
                                                });
                                    } catch (java.lang.reflect.InvocationTargetException failure) {
                                        throw failure.getCause();
                                    }
                                });
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(
                "/",
                exchange -> {
                    if (connections.get() != 0) heldConnectionDuringHttp.set(true);
                    String path = exchange.getRequestURI().getPath(),
                            method = exchange.getRequestMethod();
                    String namespace =
                            Arrays.stream(
                                            Objects.toString(
                                                            exchange.getRequestURI().getQuery(), "")
                                                    .split("&"))
                                    .filter(v -> v.startsWith("namespace="))
                                    .findFirst()
                                    .orElse("namespace=provisioning")
                                    .substring(10);
                    String owner = "namespace:official:" + namespace;
                    JsonNode body =
                            method.equals("GET")
                                    ? ConfigurationStore.JSON.createObjectNode()
                                    : ConfigurationStore.JSON.readTree(exchange.getRequestBody());
                    requests.add(Map.entry(method + " " + path, body));
                    JsonNode response = ConfigurationStore.JSON.createObjectNode();
                    int status = 200;
                    if (path.equals("/api/v1/agents") && method.equals("POST")) {
                        if (body.has("id")) {
                            var registered = (ObjectNode) body.deepCopy();
                            registered.remove("definition");
                            registered.put("status", "active");
                            var definition = (ObjectNode) body.path("definition").deepCopy();
                            definition.put("version", 1);
                            var reply = ConfigurationStore.JSON.createObjectNode();
                            reply.set("agent", registered);
                            reply.set("definition", definition);
                            agents.put(body.path("id").asText(), reply);
                            response = reply;
                        }
                    } else if (path.startsWith("/api/v1/agents/") && method.equals("GET")) {
                        response = agents.get(path.substring("/api/v1/agents/".length()));
                        if (response == null) status = 404;
                    } else if (path.equals("/api/memory-stores") && method.equals("POST")) {
                        int n = creates.incrementAndGet();
                        if (!createFailure.equals("before")) {
                            var store =
                                    ConfigurationStore.JSON
                                            .createObjectNode()
                                            .put(
                                                    "id",
                                                    createdIdOverride == null
                                                            ? "ms_" + n
                                                            : createdIdOverride)
                                            .put(
                                                    "ownerId",
                                                    wrongOwner ? "namespace:official:wrong" : owner)
                                            .put("name", body.path("name").asText())
                                            .put("description", body.path("description").asText());
                            stores.put(store.path("id").asText(), store);
                            response = store;
                        }
                        if (!createFailure.isEmpty()) status = 503;
                    } else if (path.equals("/api/memory-stores") && method.equals("GET")) {
                        var list = ConfigurationStore.JSON.createArrayNode();
                        stores.values().stream()
                                .filter(s -> s.path("ownerId").asText().equals(owner))
                                .forEach(list::add);
                        response = list;
                    } else if (path.startsWith("/api/memory-stores/")) {
                        String id = path.split("/")[3];
                        if (path.endsWith("/memories/seed.txt")) {
                            if (method.equals("PUT")) {
                                writes.incrementAndGet();
                                if (body.path("expectedVersion").asInt(-1) != 0) {
                                    status = 400;
                                } else if (documents.containsKey(id)) {
                                    status = 409;
                                } else if (!writeFailure.equals("before")) {
                                    response =
                                            ConfigurationStore.JSON
                                                    .createObjectNode()
                                                    .put("storeId", id)
                                                    .put("path", "seed.txt")
                                                    .put("headVersion", 1)
                                                    .put("content", body.path("content").asText());
                                    documents.put(id, (ObjectNode) response);
                                }
                                if (!writeFailure.isEmpty()) status = 503;
                            } else {
                                response = documents.get(id);
                                if (response == null) status = 404;
                            }
                        } else {
                            response = stores.get(id);
                            if (response == null) status = 404;
                        }
                    } else if (path.equals("/api/workspaces")) {
                        response = ConfigurationStore.JSON.createObjectNode().put("id", "ws_fixed");
                    } else if (path.endsWith("/publish")) {
                        response =
                                ConfigurationStore.JSON
                                        .createObjectNode()
                                        .put("version", 1)
                                        .put("digest", "fixed-workspace");
                    }
                    byte[] bytes =
                            ConfigurationStore.JSON.writeValueAsBytes(
                                    response == null ? Map.of() : response);
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
        upstream.start();
        var scopes = ConfigurationStore.JSON.createArrayNode();
        for (var p : List.of(alice, bob))
            scopes.addObject()
                    .put("tenantId", p.tenantId())
                    .put("workspaceId", p.workspaceId())
                    .put("userId", p.userId())
                    .put("officialTenant", "official")
                    .put("officialNamespace", p.userId());
        official =
                new OfficialServiceClient(
                        URI.create("http://127.0.0.1:" + upstream.getAddress().getPort()),
                        "controlled-cp-token",
                        scopes);
        projection = new OfficialMemoryProjection(data, official);
    }

    public @AfterEach void cleanup() throws Exception {
        if (upstream != null) upstream.stop(0);
        if (raw != null)
            try (var c = raw.getConnection();
                    var s = c.createStatement()) {
                s.execute("SHUTDOWN");
            }
    }

    ObjectNode snapshot(String text) throws Exception {
        var snapshot =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("schemaVersion", "studio-memory-snapshot/1")
                        .put("memberKey", "agent");
        snapshot.putArray("items")
                .addObject()
                .put("resourceId", "00000000-0000-4000-8000-000000000001")
                .put("revision", "1")
                .put("text", text)
                .put("contentSha256", Passwords.digest(text));
        return snapshot;
    }

    String code(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(ConfigurationStore.Failure.class, action).getMessage();
    }

    @Test
    void immutableProjectionIsScopedAndPersistedWithoutHoldingConnectionAcrossHttp()
            throws Exception {
        var snapshot = snapshot("fixed private seed");
        var first = projection.prepare(alice, agent, snapshot);
        assertEquals(1, creates.get());
        assertEquals(1, writes.get());
        assertEquals("seed.txt", first.at("/fixedManifest/documents/0/path").asText());
        assertEquals(1, first.at("/fixedManifest/documents/0/headVersion").asInt());
        assertFalse(first.toString().contains("fixed private seed"));
        assertEquals(
                first,
                new OfficialMemoryProjection(data, official).prepare(alice, agent, snapshot));
        assertEquals(1, creates.get());
        assertEquals(1, writes.get());
        assertEquals(0, connections.get());
        assertFalse(heldConnectionDuringHttp.get());
        String receipt = new Jdbc(raw).read(c -> Jdbc.text(
                Jdbc.one(c, "SELECT response_json FROM studio_biz_request_view"), "response_json"));
        assertTrue(receipt.contains("complete"));
        assertFalse(receipt.contains("fixed private seed"));
        var second = projection.prepare(bob, agent, snapshot);
        assertNotEquals(first.path("storeIds"), second.path("storeIds"));
        assertEquals(
                "namespace:official:consumer-a",
                stores.get(first.at("/storeIds/0").asText()).path("ownerId").asText());
        assertEquals(
                "namespace:official:consumer-b",
                stores.get(second.at("/storeIds/0").asText()).path("ownerId").asText());
        assertEquals(2, creates.get());
        assertEquals(2, writes.get());
    }

    @Test
    void changedConfigurationRequiresNewIdentityAndOldProjectionNeverChanges() throws Exception {
        var old = projection.prepare(alice, agent, snapshot("first"));
        assertEquals(
                "MEMORY_PROJECTION_CONFLICT",
                code(() -> projection.prepare(alice, agent, snapshot("second"))));
        assertEquals(1, creates.get());
        var next = projection.prepare(alice, UUID.randomUUID().toString(), snapshot("second"));
        assertNotEquals(old.path("storeIds"), next.path("storeIds"));
        assertEquals(
                "first", documents.get(old.at("/storeIds/0").asText()).path("content").asText());
        assertEquals(old, projection.prepare(alice, agent, snapshot("first")));
    }

    @Test
    void uncertainCreateRecoversOnlyUniqueReadbackAndNeverPostsTwice() throws Exception {
        createFailure = "after";
        assertEquals(
                "MEMORY_PROJECTION_RESULT_UNKNOWN",
                code(() -> projection.prepare(alice, agent, snapshot("seed"))));
        createFailure = "";
        var restored =
                new OfficialMemoryProjection(data, official)
                        .prepare(alice, agent, snapshot("seed"));
        assertEquals("ms_1", restored.at("/storeIds/0").asText());
        assertEquals(1, creates.get());
        assertEquals(1, writes.get());
        String secondAgent = UUID.randomUUID().toString();
        createFailure = "before";
        assertEquals(
                "MEMORY_PROJECTION_RESULT_UNKNOWN",
                code(() -> projection.prepare(alice, secondAgent, snapshot("seed"))));
        createFailure = "";
        assertEquals(
                "MEMORY_PROJECTION_RESULT_UNKNOWN",
                code(() -> projection.prepare(alice, secondAgent, snapshot("seed"))));
        assertEquals(2, creates.get(), "No second POST even when GET finds no matching store");
    }

    @Test
    void duplicateCreateRecoveryAndForeignOwnerAreRejectedWithoutWriting() throws Exception {
        createFailure = "after";
        assertEquals(
                "MEMORY_PROJECTION_RESULT_UNKNOWN",
                code(() -> projection.prepare(alice, agent, snapshot("seed"))));
        stores.put("duplicate", stores.get("ms_1").deepCopy().put("id", "duplicate"));
        createFailure = "";
        assertEquals(
                "MEMORY_PROJECTION_AMBIGUOUS",
                code(() -> projection.prepare(alice, agent, snapshot("seed"))));
        assertEquals(0, writes.get());
        assertEquals(1, creates.get());
        wrongOwner = true;
        assertEquals(
                "MEMORY_PROJECTION_SCOPE_MISMATCH",
                code(() -> projection.prepare(bob, agent, snapshot("seed"))));
        assertEquals(0, writes.get());
    }

    @Test
    void uncertainPutOnlyReadsAndVersionOrContentDriftIsNeverRepaired() throws Exception {
        writeFailure = "after";
        assertEquals(
                "MEMORY_PROJECTION_RESULT_UNKNOWN",
                code(() -> projection.prepare(alice, agent, snapshot("seed"))));
        writeFailure = "";
        var restored = projection.prepare(alice, agent, snapshot("seed"));
        assertEquals(1, writes.get());
        String id = restored.at("/storeIds/0").asText();
        documents.get(id).put("headVersion", 2);
        assertEquals(
                "MEMORY_PROJECTION_DRIFT",
                code(() -> projection.prepare(alice, agent, snapshot("seed"))));
        documents.get(id).put("headVersion", 1).put("content", "changed");
        assertEquals(
                "MEMORY_PROJECTION_DRIFT",
                code(() -> projection.prepare(alice, agent, snapshot("seed"))));
        assertEquals(1, writes.get());
        String nextAgent = UUID.randomUUID().toString();
        writeFailure = "before";
        assertEquals(
                "MEMORY_PROJECTION_RESULT_UNKNOWN",
                code(() -> projection.prepare(alice, nextAgent, snapshot("seed"))));
        writeFailure = "";
        assertEquals(
                "MEMORY_PROJECTION_RESULT_UNKNOWN",
                code(() -> projection.prepare(alice, nextAgent, snapshot("seed"))));
        assertEquals(2, writes.get());
    }

    @Test
    void invalidSnapshotAndUnprovisionedConsumerFailBeforeAnyNetworkMutation() throws Exception {
        OfficialMemoryProjection.validateSnapshot(
                snapshot("valid member key").put("memberKey", "0-member"));
        var invalid = snapshot("seed");
        ((ObjectNode) invalid.at("/items/0")).put("contentSha256", "0".repeat(64));
        assertEquals(
                "MEMORY_SNAPSHOT_INVALID", code(() -> projection.prepare(alice, agent, invalid)));
        var unprovisioned = new WorkspacePrincipal("other-tenant", "space", "consumer-a");
        assertEquals(
                "OFFICIAL_SCOPE_NOT_PROVISIONED",
                code(() -> projection.prepare(unprovisioned, agent, snapshot("seed"))));
        assertTrue(requests.isEmpty());
    }

    @Test
    void nonOfficialOrMalformedStoreIdsCannotEnterFixedManifest() throws Exception {
        for (String invalid :
                List.of("shared-global", "ms_", "ms_" + "a".repeat(121), "ms_a/escape")) {
            createdIdOverride = invalid;
            assertEquals(
                    "MEMORY_PROJECTION_DRIFT",
                    code(
                            () ->
                                    projection.prepare(
                                            alice,
                                            UUID.randomUUID().toString(),
                                            snapshot("seed"))));
            assertEquals(
                    0,
                    writes.get(),
                    "An invalid created ID must never reach document initialization");
            var manifest =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("schemaVersion", "studio-fixed-memory/1");
            manifest.putArray("documents")
                    .addObject()
                    .put("storeId", invalid)
                    .put("path", "seed.txt")
                    .put("headVersion", 1)
                    .put("contentSha256", "a".repeat(64));
            var ids = ConfigurationStore.JSON.createArrayNode().add(invalid);
            assertEquals(
                    "MEMORY_MANIFEST_INVALID",
                    code(() -> OfficialMemoryProjection.validateManifest(manifest, ids)));
        }
    }

    @Test
    void concurrentPreparationAcrossInstancesCreatesOnlyOneStoreAndDocument() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var latch = new CountDownLatch(1);
        var snapshot = snapshot("seed");
        try {
            var a =
                    pool.submit(
                            () -> {
                                latch.await();
                                return projection.prepare(alice, agent, snapshot);
                            });
            var b =
                    pool.submit(
                            () -> {
                                latch.await();
                                return new OfficialMemoryProjection(data, official)
                                        .prepare(alice, agent, snapshot);
                            });
            latch.countDown();
            assertEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertEquals(1, creates.get());
            assertEquals(1, writes.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void stagingPublishesFixedManifestAndNeverSendsPrivateSnapshot() throws Exception {
        var projected = projection.prepare(alice, agent, snapshot("seed"));
        var definition =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", "controlled")
                        .put("system", "Read only the configured memory.");
        for (String f : List.of("tools", "skills", "mcpServers")) definition.putArray(f);
        definition.set("defaultMemoryStoreIds", projected.path("storeIds"));
        definition
                .putObject("definitionFiles")
                .put(
                        OfficialMemoryProjection.FILE,
                        ConfigurationStore.JSON.writeValueAsString(
                                projected.path("fixedManifest")));
        var body = ConfigurationStore.JSON.createObjectNode();
        body.set("definition", definition);
        official.request(alice, "POST", "/api/v1/agents", body);
        var put =
                requests.stream()
                        .filter(
                                r ->
                                        r.getKey().equals("PUT /api/workspaces/ws_fixed/file")
                                                && r.getValue()
                                                        .path("path")
                                                        .asText()
                                                        .equals(OfficialMemoryProjection.FILE))
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                projected.path("fixedManifest"),
                ConfigurationStore.JSON.readTree(put.getValue().path("content").asText()));
        var sent = requests.get(requests.size() - 1).getValue().path("definition");
        assertEquals(projected.path("storeIds"), sent.path("defaultMemoryStoreIds"));
        assertEquals("ws_fixed", sent.path("workspaceId").asText());
        assertFalse(sent.has("_studioMemorySnapshot"));
        assertFalse(sent.has("definitionFiles"));
        int count = requests.size();
        definition.set("_studioMemorySnapshot", snapshot("seed"));
        assertEquals(
                "MEMORY_PROJECTION_REQUIRED",
                code(() -> official.request(alice, "POST", "/api/v1/agents", body)));
        assertEquals(count, requests.size());
        definition.remove("_studioMemorySnapshot");
        definition.putArray("defaultMemoryStoreIds").add("wrong_store");
        assertEquals(
                "MEMORY_MANIFEST_INVALID",
                code(() -> official.request(alice, "POST", "/api/v1/agents", body)));
        assertEquals(count, requests.size());
    }
}
