package io.agentstudio.knowledge.elastic;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.knowledge.KnowledgeSupport.Failure;
import io.agentstudio.knowledge.elastic.KnowledgeElastic.Item;
import io.agentstudio.knowledge.elastic.KnowledgeElastic.Scope;
import io.agentstudio.knowledge.service.KnowledgeOperations;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

/** Exercise the production client on a loopback-only fixture, without an Elasticsearch process. */
class KnowledgeElasticTest {
    private static final String TENANT = "234879637c5084c38476fb83bef4c990b7770badf011c139503193e4fc5e536e";
    private static final String BASE = "965811d99762f142dc0a8de0b46e098d89bda1e33096e6a663c8631f03391f5a";
    private static final String STEM = "studio-test-v2-k" + BASE + "-d";
    private static final String INDEX = STEM + "3";
    private final Scope scope = new Scope("TenantAlpha", "LibraryAlpha", "b".repeat(64), 3);
    private final String generation = UUID.randomUUID().toString();
    private final String auth = UUID.randomUUID().toString();
    private final float[] vector = {1, 0, -1};

    private record Call(String method, String path, String query, String type, String body) {}

    private record Reply(int status, String text, boolean chunked) {
        Reply(int status, String text) {
            this(status, text, false);
        }
    }

    private final List<Call> requests = new CopyOnWriteArrayList<>();
    private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<KnowledgeElastic> clients = new ArrayList<>();
    private HttpServer server;
    private volatile boolean invalidRequest;

    @AfterEach
    void stop() {
        try {
            clients.forEach(KnowledgeElastic::close);
        } finally {
            if (server != null) server.stop(0);
        }
        assertFalse(invalidRequest, "Unexpected request or incorrect Elasticsearch authentication");
        assertTrue(replies.isEmpty(), "Expected request did not reach the loopback fixture");
    }

    private Map<String, String> settings() {
        return new HashMap<>(Map.of(
                "STUDIO_ENV", "test",
                "STUDIO_KNOWLEDGE_ES_URL", "https://search.invalid",
                "STUDIO_KNOWLEDGE_ES_INDEX_PREFIX", "studio-test",
                "STUDIO_KNOWLEDGE_ES_API_KEY", auth,
                "STUDIO_KNOWLEDGE_ES_TIMEOUT_MS", "15000",
                "STUDIO_KNOWLEDGE_ES_CONNECT_TIMEOUT_MS", "3000",
                "STUDIO_KNOWLEDGE_ES_MAX_RESPONSE_BYTES", "2097152"));
    }

    private KnowledgeElastic client(Map<String, String> config) {
        var client = KnowledgeElastic.platform(config);
        clients.add(client);
        return client;
    }

    private KnowledgeElastic index() throws IOException {
        return index("studio-test");
    }

    private KnowledgeElastic index(String prefix) throws IOException {
        return index(prefix, 2097152);
    }

    private KnowledgeElastic index(String prefix, int maxResponseBytes) throws IOException {
        if (server == null) {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    var uri = exchange.getRequestURI();
                    var headers = exchange.getRequestHeaders();
                    String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                    requests.add(new Call(exchange.getRequestMethod(), uri.getPath(), uri.getQuery(),
                            headers.getFirst("Content-Type"), body));
                    var reply = replies.poll();
                    if (reply == null || !List.of("ApiKey " + auth).equals(headers.get("Authorization"))
                            || uri.toString().contains(auth)) {
                        invalidRequest = true;
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    var bytes = reply.text().getBytes(UTF_8);
                    exchange.getResponseHeaders().set("X-Elastic-Product", "Elasticsearch");
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    if (reply.status() == 307)
                        exchange.getResponseHeaders().set("Location", "http://127.0.0.1:"
                                + exchange.getLocalAddress().getPort() + "/redirect-target");
                    exchange.sendResponseHeaders(reply.status(), reply.chunked() ? 0 : bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
        }
        var config = settings();
        config.put("STUDIO_KNOWLEDGE_ES_URL", "http://127.0.0.1:" + server.getAddress().getPort());
        config.put("STUDIO_KNOWLEDGE_ES_INDEX_PREFIX", prefix);
        config.put("STUDIO_KNOWLEDGE_ES_MAX_RESPONSE_BYTES", Integer.toString(maxResponseBytes));
        return client(config);
    }

    private void ok(String body) {
        replies.add(new Reply(200, body));
    }

    private void absent() {
        replies.add(new Reply(404, "{\"error\":{\"type\":\"index_not_found_exception\"}}"));
    }

    private void create() {
        absent();
        ok("{\"acknowledged\":true,\"index\":\"" + INDEX + "\"}");
    }

    private String id(int index) {
        return scope.modelKey() + "." + generation + "." + index;
    }

    private ObjectNode hit() {
        var hit = JSON.createObjectNode().put("_index", INDEX).put("_id", id(7)).put("_score", 0.75);
        hit.putObject("_source").put("tenant", TENANT).put("base", BASE)
                .put("model", scope.modelKey()).put("generation", generation).put("chunk", 7);
        return hit;
    }

    private String matches(JsonNode hit) {
        return "{\"status\":200,\"timed_out\":false,\"_shards\":{\"failed\":0},\"hits\":{\"hits\":[" + hit + "]}}";
    }

    @Test
    void recallRangeUsesShanghaiPartitionsAndOneScopedSearchAfterCursor() throws Exception {
        var es = index();
        long midnight = java.time.Instant.parse("2026-12-31T16:00:00Z").toEpochMilli();
        var range = JSON.createObjectNode().put("from", midnight - 1).put("to", midnight).put("source", "test");
        range.putArray("allowed").add(BASE);
        var reply = JSON.createObjectNode();
        var rows = reply.putObject("hits").putArray("hits");
        for (int i = 20; i >= 0; --i)
            rows.addObject().putObject("_source").put("time", i == 0 ? midnight - 1 : midnight)
                    .put("id", new UUID(0, i).toString()).put("baseId", BASE);
        ok(reply.toString());
        var result = es.journal("tenant", "space", false, range);
        assertEquals(20, result.path("items").size());
        assertEquals(midnight + "_" + new UUID(0, 1), result.path("cursor").asText());
        var first = requests.get(0);
        assertEquals("/studio-test-recall-v1-2026-12,studio-test-recall-v1-2027-01/_search", first.path());
        assertTrue(first.query().contains("ignore_unavailable=true"));
        assertTrue(first.query().contains("allow_no_indices=true"));
        var request = JSON.readTree(first.body());
        var filter = request.at("/query/bool/filter");
        String route = filter.at("/0/term/scope").asText();
        assertFalse(route.isEmpty());
        assertTrue(first.query().contains("routing=" + route));
        assertEquals(BASE, filter.at("/1/terms/baseId/0").asText());
        assertEquals(midnight - 1, filter.at("/2/range/time/gte").asLong());
        assertEquals(midnight, filter.at("/2/range/time/lte").asLong());
        assertEquals("test", filter.at("/3/term/source").asText());
        assertEquals("desc", request.at("/sort/0/time").asText());
        assertEquals("desc", request.at("/sort/1/id").asText());

        range.set("cursor", result.get("cursor"));
        ok(matches(rows.get(20)));
        var second = es.journal("tenant", "space", false, range);
        assertEquals(midnight - 1, second.at("/items/0/time").asLong());
        assertFalse(second.has("cursor"));
        var next = JSON.readTree(requests.get(1).body());
        assertEquals(midnight, next.at("/search_after/0").asLong());
        assertEquals(new UUID(0, 1).toString(), next.at("/search_after/1").asText());
        assertEquals(filter, next.at("/query/bool/filter"));
        absent();
        assertTrue(es.journal("tenant", "space", false, range).path("items").isEmpty());
        assertThrows(Failure.class, () -> es.journal("tenant", "space", true, range));
        range.put("to", midnight - 2);
        assertThrows(Failure.class, () -> es.journal("tenant", "space", false, range));
    }

    @Test
    void recallPagesRequestExactFilteredCountsAndUseCursorsBeyondTheResultWindow() throws Exception {
        var es = index();
        var filter = JSON.createObjectNode().put("month", "2026-12").put("pageSize", 12)
                .put("offset", 24).put("queryKey", "test-key");
        filter.putArray("allowed").add(BASE);
        var response = JSON.createObjectNode();
        var hits = response.putObject("hits");
        var total = hits.putObject("total").put("value", 50_001).put("relation", "eq");
        var rows = hits.putArray("hits");
        long time = 1_796_054_400_000L;
        for (int i = 12; i >= 0; i--)
            rows.addObject().putObject("_source").put("time", time).put("id", new UUID(0, i).toString())
                    .put("baseId", BASE);
        ok(response.toString());
        var page = es.journal("tenant", "space", false, filter);
        assertEquals(50_001, page.required("total").asInt());
        assertEquals(12, page.required("items").size());
        assertEquals(time + "_" + new UUID(0, 1), page.required("cursor").asText());
        var search = JSON.readTree(requests.get(0).body());
        assertTrue(search.required("track_total_hits").asBoolean());
        assertEquals(13, search.required("size").asInt());
        assertEquals(24, search.required("from").asInt());
        assertEquals(BASE, search.at("/query/bool/filter/1/terms/baseId/0").asText());
        assertEquals("test-key", search.at("/query/bool/filter/2/term/queryKey").asText());
        filter.set("cursor", page.get("cursor"));
        assertThrows(Failure.class, () -> es.journal("tenant", "space", false, filter));
        filter.remove("offset");
        total.put("relation", "gte");
        ok(response.toString());
        var next = es.journal("tenant", "space", false, filter);
        assertFalse(next.has("total"));
        assertTrue(next.has("cursor"));
        var after = JSON.readTree(requests.get(1).body());
        assertFalse(after.has("from"));
        assertEquals(time, after.at("/search_after/0").asLong());
        filter.remove("cursor");
        filter.put("pageSize", 48).put("offset", 9984);
        assertThrows(Failure.class, () -> es.journal("tenant", "space", false, filter));
        filter.put("offset", 9936);
        absent();
        assertEquals(0, es.journal("tenant", "space", false, filter).required("total").asLong());
        assertEquals(49, JSON.readTree(requests.get(2).body()).required("size").asInt());
    }

    @Test
    void credentialsAndOriginAreStrictlyServerControlled() {
        var empty = client(Map.of());
        assertFalse(empty.configured());
        assertThrows(Failure.class, () -> empty.put(scope, generation, List.of(new Item(7, "x", vector))));
        for (String url : List.of("http://search.invalid", "https://user@search.invalid",
                "https://search.invalid/?key=" + auth, "https://search.invalid/tenant",
                "https://169.254.169.254", "https://127.0.0.2", "file:///tmp/test")) {
            var config = settings();
            config.put("STUDIO_KNOWLEDGE_ES_URL", url);
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> client(config));
            assertFalse(failure.toString().contains(auth));
        }
        var config = settings();
        config.remove("STUDIO_KNOWLEDGE_ES_API_KEY");
        assertThrows(IllegalArgumentException.class,
                () -> client(config));
        config.put("STUDIO_KNOWLEDGE_ES_USER", "test");
        config.put("STUDIO_KNOWLEDGE_ES_PASSWORD", auth);
        assertTrue(client(config).configured());
        config.put("STUDIO_KNOWLEDGE_ES_INDEX_PREFIX", "index,*");
        assertThrows(IllegalArgumentException.class,
                () -> client(config));
    }

    @Test
    void loopbackHttpRequiresAnExplicitLocalProfile() {
        var config = settings();
        config.put("STUDIO_KNOWLEDGE_ES_URL", "http://127.0.0.1:9200");
        for (String profile : List.of("development", "test")) {
            config.put("STUDIO_ENV", profile);
            assertTrue(client(config).configured());
        }
        for (String profile : List.of("production", "prod", "unknown")) {
            config.put("STUDIO_ENV", profile);
            assertThrows(IllegalArgumentException.class, () -> client(config));
        }
        config.remove("STUDIO_ENV");
        assertThrows(IllegalArgumentException.class, () -> client(config));
    }

    @Test
    void invalidPrivateTrustMaterialCannotLeakPathsOrDisableValidation(@TempDir Path directory)
            throws Exception {
        Path invalid = Files.writeString(directory.resolve(auth), auth);
        var config = settings();
        config.put("STUDIO_KNOWLEDGE_ES_CA_FILE", invalid.toString());
        var error = assertThrows(IllegalArgumentException.class,
                () -> client(config));
        assertFalse(error.toString().contains(auth));
        assertNull(error.getCause());
        config.put("STUDIO_KNOWLEDGE_ES_URL", "http://127.0.0.1:9200");
        assertThrows(IllegalArgumentException.class,
                () -> client(config));
    }

    @Test
    void rejectsWrongMappingBeforeWritingAndDoesNotRetryAConcurrentCreate() throws Exception {
        absent();
        replies.add(new Reply(400, "{\"error\":{\"type\":\"resource_already_exists_exception\"}}"));
        ok("{\"" + INDEX + "\":{\"mappings\":{\"properties\":{\"vector\":{\"dims\":5}}}}}");
        var es = index();
        assertThrows(Failure.class, () -> es.put(scope, generation, List.of(new Item(7, "文档", vector))));
        assertEquals(List.of("GET", "PUT", "GET"), requests.stream().map(Call::method).toList());
    }

    @Test
    void invalidInputsAndEmptyAccessListNeverReachTransport() throws Exception {
        var es = index();
        assertTrue(es.search(scope, List.of(), "测试", vector, 10).vectors().isEmpty());
        for (float[] invalid : List.of(new float[]{1}, new float[3], new float[]{0, 1, Float.NaN})) {
            assertThrows(Failure.class, () -> es.put(scope, generation,
                    List.of(new Item(1, "甲", vector), new Item(2, "乙", invalid))));
            assertThrows(Failure.class, () -> es.search(scope, List.of(generation), "甲", invalid, 3));
        }
        assertThrows(Failure.class, () -> es.search(scope, List.of(generation), "", null, 1));
        assertThrows(Failure.class, () -> es.search(scope, List.of("*"), "x", vector, 1));
        assertThrows(Failure.class, () -> es.remove(scope, "*"));
        assertThrows(Failure.class, () -> es.put(scope, generation,
                List.of(new Item(1, "甲", vector), new Item(1, "乙", vector))));
        assertTrue(requests.isEmpty());
    }

    @Test
    void isolatesEnvironmentTenantLibraryCaseAndDimensionsButFiltersModelWithinOneIndex() throws Exception {
        var es = index();
        for (var current : List.of(scope,
                new Scope("tenantAlpha", scope.baseId(), scope.modelKey(), 3),
                new Scope(scope.tenantId(), "libraryAlpha", scope.modelKey(), 3),
                new Scope(scope.tenantId(), scope.baseId(), scope.modelKey(), 4),
                new Scope(scope.tenantId(), scope.baseId(), "e".repeat(64), 3))) {
            absent();
            es.remove(current, generation);
        }
        absent();
        index("another-test").remove(scope, generation);
        var paths = requests.stream().map(Call::path).toList();
        assertEquals(5L, paths.stream().distinct().count());
        assertEquals("/" + INDEX + "/_delete_by_query", paths.get(0));
        assertEquals("/" + STEM + "4/_delete_by_query", paths.get(3));
        assertEquals(paths.get(0), paths.get(4));
        assertEquals("e".repeat(64), JSON.readTree(requests.get(4).body())
                .at("/query/bool/filter/2/term/model").textValue());
        assertEquals(paths.get(0).replace("studio-test", "another-test"), paths.get(5));
        for (var path : paths) assertTrue(path.matches("/[a-z-]+-v2-k[0-9a-f]{64}-d[34]/_delete_by_query"));
    }

    @Test
    void writesExplicitMappingAndChecksEveryBulkResult() throws Exception {
        var es = index();
        create();
        ok("{\"errors\":false,\"items\":[{\"index\":{\"_index\":\"" + INDEX
                + "\",\"_id\":\"" + id(7) + "\",\"status\":201}}]}");
        String text = "知识库\nline two";
        es.put(scope, generation, List.of(new Item(7, text, vector)));
        assertEquals(3, requests.size());
        assertEquals("PUT", requests.get(1).method());
        var mapping = JSON.readTree(requests.get(1).body()).at("/mappings/properties");
        assertEquals("dense_vector", mapping.at("/vector/type").asText());
        assertEquals(3, mapping.at("/vector/dims").asInt());
        assertEquals("cosine", mapping.at("/vector/similarity").asText());
        assertEquals("text", mapping.at("/text/type").asText());
        assertEquals("cjk", mapping.at("/text/analyzer").asText());
        assertEquals("BM25", mapping.at("/text/similarity").asText());
        var bulk = requests.get(2);
        assertEquals("/" + INDEX + "/_bulk", bulk.path());
        assertTrue(bulk.query().contains("refresh=wait_for"));
        assertTrue(bulk.type().startsWith("application/x-ndjson"));
        String[] lines = bulk.body().split("\n", -1);
        assertEquals(3, lines.length);
        assertEquals("", lines[2]);
        assertEquals(id(7), JSON.readTree(lines[0]).at("/index/_id").asText());
        var doc = JSON.readTree(lines[1]);
        assertEquals(text, doc.path("text").asText());
        assertEquals(TENANT, doc.path("tenant").asText());
        assertEquals(BASE, doc.path("base").asText());
        assertFalse(bulk.body().contains(scope.tenantId()));
        assertFalse(bulk.body().contains(scope.baseId()));
        assertEquals(generation, doc.path("generation").asText());
        assertEquals(3, doc.path("vector").size());
        var mappingReply = JSON.createObjectNode();
        mappingReply.set(INDEX, JSON.readTree(requests.get(1).body()));
        ok(mappingReply.toString());
        ok("{\"errors\":true,\"items\":[{\"index\":{\"status\":400,\"reason\":\"" + auth + "\"}}]}");
        var failure = assertThrows(Failure.class, () -> es.put(scope, generation, List.of(new Item(7, text, vector))));
        assertFalse(failure.toString().contains(auth));
        assertEquals(5, requests.size());
    }

    private void assertScope(JsonNode filter) {
        assertEquals(TENANT, filter.at("/0/term/tenant").asText());
        assertEquals(BASE, filter.at("/1/term/base").asText());
        assertEquals(scope.modelKey(), filter.at("/2/term/model").asText());
        assertEquals(generation, filter.at("/3/terms/generation/0").asText());
    }

    @Test
    void filtersBothRetrievalRoutesBeforeRankingAndRestoresCosine() throws Exception {
        String result = matches(hit());
        ok("{\"responses\":[" + result + "," + result + "]}");
        var hits = index().search(scope, List.of(generation), "A\nB", vector, 4);
        assertEquals(0.75, hits.lexical().get(0).score());
        assertEquals(0.5, hits.vectors().get(0).score());
        assertEquals(7, hits.vectors().get(0).chunkIndex());
        var request = requests.get(0);
        assertEquals("/" + INDEX + "/_msearch", request.path());
        String[] lines = request.body().split("\n", -1);
        assertEquals(5, lines.length);
        assertEquals("", lines[4]);
        var lexical = JSON.readTree(lines[1]);
        var knn = JSON.readTree(lines[3]);
        assertScope(lexical.at("/query/bool/filter"));
        assertScope(knn.at("/knn/filter/bool/filter"));
        assertEquals(4, knn.at("/knn/k").asInt());
        assertFalse(lexical.path("_source").toString().contains("text"));
        assertFalse(knn.path("_source").toString().contains("vector"));
    }

    @Test
    void honorsSingleRouteAndRejectsOutOfScopeOrPartialResponses() throws Exception {
        var es = index();
        for (int i = 0; i < 2; i++) ok("{\"responses\":[" + matches(hit()) + "]}");
        assertTrue(es.search(scope, List.of(generation), "", vector, 5).lexical().isEmpty());
        assertTrue(es.search(scope, List.of(generation), "A", null, 5).vectors().isEmpty());
        assertFalse(requests.get(1).body().contains("query_vector"));
        for (String key : List.of("tenant", "base", "model", "generation")) {
            var wrong = hit();
            ((ObjectNode) wrong.path("_source")).put(key, "other");
            ok("{\"responses\":[" + matches(wrong) + "]}");
            assertThrows(Failure.class, () -> es.search(scope, List.of(generation), "", vector, 1));
        }
        ok("{\"responses\":[" + matches(hit()).replace("\"failed\":0", "\"failed\":1") + "]}");
        assertThrows(Failure.class, () -> es.search(scope, List.of(generation), "A", null, 1));
        replies.add(new Reply(302, auth));
        var failure = assertThrows(Failure.class, () -> es.search(scope, List.of(generation), "A", null, 1));
        assertFalse(failure.toString().contains(auth));
    }

    @Test
    void doesNotRetryRateLimitedSearchOrAnAmbiguousWrite() throws Exception {
        var es = index();
        replies.add(new Reply(429, auth));
        var busy = assertThrows(Failure.class,
                () -> es.search(scope, List.of(generation), "query", null, 1));
        assertEquals(429, busy.status);
        assertEquals("KNOWLEDGE_ES_BUSY", busy.getMessage());
        assertEquals(1, requests.size());
        assertEquals("/" + INDEX + "/_msearch", requests.get(0).path());

        replies.add(new Reply(503, auth));
        var unknown = assertThrows(Failure.class, () -> es.remove(scope, generation));
        assertEquals(502, unknown.status);
        assertEquals("KNOWLEDGE_ES_RESULT_UNKNOWN", unknown.getMessage());
        assertEquals(2, requests.size());
        assertEquals("/" + INDEX + "/_delete_by_query", requests.get(1).path());
    }

    @Test
    void rejectsTemporaryRedirectEvenForARepeatableGetOnTheSameOrigin() throws Exception {
        var es = index();
        replies.add(new Reply(307, auth));
        var failure = assertThrows(Failure.class, () -> es.removeBase(scope.tenantId(), scope.baseId()));
        assertEquals(502, failure.status);
        assertEquals("KNOWLEDGE_ES_UNAVAILABLE", failure.getMessage());
        assertEquals(1, requests.size());
        assertEquals("GET", requests.get(0).method());
        assertEquals("/" + STEM + "*/_mapping", requests.get(0).path());
    }

    @Test
    void enforcesExactResponseByteLimitWithAndWithoutContentLength() throws Exception {
        var es = index("studio-test", 1024);
        String valid = "{\"responses\":[" + matches(hit()) + "]}";
        String atLimit = valid + " ".repeat(1024 - valid.getBytes(UTF_8).length);
        int expectedRequests = 0;
        for (boolean chunked : List.of(false, true)) {
            replies.add(new Reply(200, atLimit, chunked));
            assertEquals(1, es.search(scope, List.of(generation), "query", null, 1).lexical().size());
            replies.add(new Reply(200, atLimit + " ", chunked));
            var failure = assertThrows(Failure.class,
                    () -> es.search(scope, List.of(generation), "query", null, 1));
            assertEquals(502, failure.status);
            assertEquals("KNOWLEDGE_ES_UNAVAILABLE", failure.getMessage());
            expectedRequests += 2;
            assertEquals(expectedRequests, requests.size());
        }
    }

    @Test
    void onlyAcceptsCompleteUniqueInScopeHits() throws Exception {
        var es = index();
        String normal = matches(hit());
        for (String reply : List.of(
                normal.replace(id(7), "unexpected"),
                normal.replace(INDEX, STEM + "4"),
                normal.replace("\"timed_out\":false", "\"timed_out\":true"),
                normal.replace("\"status\":200", "\"status\":200,\"status\":200"),
                normal.replace(hit().toString(), hit() + "," + hit()))) {
            ok("{\"responses\":[" + reply + "]}");
            assertThrows(Failure.class, () -> es.search(scope, List.of(generation), "测试", null, 2));
        }
    }

    @Test
    void batchDeletionRequiresAnExplicitGenerationAllowlistAndMakesOneRequest() throws Exception {
        var es = index();
        String other = UUID.randomUUID().toString();
        assertThrows(Failure.class, () -> es.removeAll(scope, List.of()));
        assertThrows(Failure.class, () -> es.removeAll(scope, List.of(generation, "*")));
        assertThrows(Failure.class, () -> es.removeAll(scope, List.of(generation, generation)));
        assertTrue(requests.isEmpty());
        ok("{\"failures\":[],\"timed_out\":false,\"deleted\":2,\"version_conflicts\":0}");
        es.removeAll(scope, List.of(generation, other));
        assertEquals(1, requests.size());
        var request = requests.get(0);
        assertEquals("/" + INDEX + "/_delete_by_query", request.path());
        var filter = JSON.readTree(request.body()).at("/query/bool/filter");
        assertScope(filter);
        assertEquals(2, filter.at("/3/terms/generation").size());
        assertEquals(other, filter.at("/3/terms/generation/1").asText());
    }

    @Test
    void deletionIsRestrictedToOneGenerationAndCannotIgnorePartialFailures() throws Exception {
        var es = index();
        ok("{\"failures\":[],\"timed_out\":false,\"deleted\":1,\"version_conflicts\":0}");
        es.remove(scope, generation);
        var request = requests.get(0);
        assertEquals("/" + INDEX + "/_delete_by_query", request.path());
        assertTrue(request.query().contains("refresh=true"));
        assertScope(JSON.readTree(request.body()).at("/query/bool/filter"));
        ok("{\"failures\":[],\"timed_out\":false,\"deleted\":0,\"version_conflicts\":1}");
        assertThrows(Failure.class, () -> es.remove(scope, generation));
        absent();
        es.remove(scope, generation);
    }

    private static void mapped(ObjectNode result, String name, int dims) {
        result.putObject(name).putObject("mappings").putObject("properties")
                .putObject("vector").put("dims", dims);
    }

    @Test
    void wholeBaseRemovalDiscoversAllDimensionsThenDeletesOnlyExactNames() throws Exception {
        var es = index();
        var mappings = JSON.createObjectNode();
        mapped(mappings, INDEX, 3);
        mapped(mappings, STEM + "1536", 1536);
        ok(mappings.toString());
        ok("{\"acknowledged\":true}");
        absent();
        es.removeBase(scope.tenantId(), scope.baseId());
        assertEquals(List.of("GET", "DELETE", "DELETE"), requests.stream().map(Call::method).toList());
        assertEquals("/" + STEM + "*/_mapping", requests.get(0).path());
        assertEquals("/" + INDEX, requests.get(1).path());
        assertEquals("/" + STEM + "1536", requests.get(2).path());
        ok("{}");
        es.removeBase(scope.tenantId(), scope.baseId());
        assertEquals(4, requests.size());
        ok(mappings.toString());
        ok("{\"acknowledged\":false}");
        assertThrows(Failure.class, () -> es.removeBase(scope.tenantId(), scope.baseId()));
    }

    @Test
    void rejectsUnexpectedNamesBeforeAnyIndexIsDeleted() throws Exception {
        var es = index();
        assertThrows(Failure.class, () -> es.removeBase("*", scope.baseId()));
        assertThrows(Failure.class, () -> es.removeBase(scope.tenantId(), "other,*"));
        assertTrue(requests.isEmpty());
        for (var name : List.of("studio-test-v1-d7", STEM + "07", STEM + "8", STEM + "7,*",
                STEM.replace(BASE, "a".repeat(64)) + "7")) {
            var mappings = JSON.createObjectNode();
            mapped(mappings, INDEX, 3);
            mapped(mappings, name, 7);
            ok(mappings.toString());
            assertThrows(Failure.class, () -> es.removeBase(scope.tenantId(), scope.baseId()));
        }
        assertTrue(requests.stream().allMatch(request -> request.method().equals("GET")));
    }

    @Test
    void serviceRequiresExplicitWholeBaseDeletionAndRetainsGenerationCleanup() throws Exception {
        try (var service = new KnowledgeOperations(index(), Runnable::run)) {
            var body = JSON.createObjectNode().put("base", scope.baseId());
            assertThrows(Failure.class, () -> service.run("remove", scope.tenantId(), body, null));
            body.put("deleteBase", "true");
            assertThrows(Failure.class, () -> service.run("remove", scope.tenantId(), body, null));
            assertTrue(requests.isEmpty());
            body.put("deleteBase", true);
            ok("{}");
            assertTrue(service.run("remove", scope.tenantId(), body, null).path("accepted").asBoolean());
            assertEquals("/" + STEM + "*/_mapping", requests.get(0).path());
            body.putArray("generations").addObject().put("generation", generation)
                    .put("modelKey", scope.modelKey()).put("dimensions", 3);
            assertThrows(Failure.class, () -> service.run("remove", scope.tenantId(), body, null));
            body.remove("deleteBase");
            absent();
            service.run("remove", scope.tenantId(), body, null);
            assertEquals("/" + INDEX + "/_delete_by_query", requests.get(1).path());
            assertEquals(2, requests.size());
        }
    }
}
