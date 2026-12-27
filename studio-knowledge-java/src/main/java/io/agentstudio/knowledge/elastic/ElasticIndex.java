package io.agentstudio.knowledge.elastic;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;
import static io.agentstudio.knowledge.elastic.ElasticClientFactory.KEY;
import static io.agentstudio.knowledge.elastic.ElasticTransport.unavailable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;

import io.agentstudio.knowledge.engine.KnowledgeEngine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.elasticsearch.client.RestClient;

/**
 * One physical index per tenant, library and vector dimension. Raw owner IDs stay local.
 * Candidate selection always uses the caller's active generation allowlist on both routes.
 */
final class ElasticIndex implements KnowledgeElastic {
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,128}");
    private static final Pattern MODEL = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern GENERATION =
            Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    private static final List<String> FIELDS = List.of("tenant", "base", "model", "generation", "chunk");
    private static final int MAX_BULK_BYTES = 4 * 1024 * 1024;
    private static final int MAX_BULK_COUNT = 256;
    private final ElasticTransport transport;
    private final String prefix;
    private final RecallIndex recalls;

    @Override public JsonNode journal(String tenant, String space, boolean write, JsonNode input) throws Exception {
        if (recalls == null) throw fail(503, "KNOWLEDGE_ES_NOT_CONFIGURED");
        return recalls.handle(digest(tenant + '\0' + space), write, input);
    }

    ElasticIndex(Map<String, String> config, RestClient client) {
        if (ElasticClientFactory.value(config, "URL") == null) {
            transport = null;
            recalls = null;
            prefix = null;
            return;
        }
        prefix = ElasticClientFactory.value(config, "INDEX_PREFIX");
        if (prefix == null || !prefix.matches("[a-z0-9][a-z0-9_-]{0,62}"))
            throw new IllegalArgumentException("Invalid " + KEY + "INDEX_PREFIX");
        transport = new ElasticTransport(config, client);
        recalls = new RecallIndex(transport, prefix);
    }

    @Override
    public void close() {
        if (transport != null) transport.close();
    }

    @Override
    public boolean configured() {
        return transport != null;
    }

    private record Projection(String index, String tenant, String base, String modelKey, int dimensions) {
        String id(String generation, int chunk) {
            return modelKey + "." + generation + "." + chunk;
        }
    }

    private static String digest(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String libraryKey(String tenantId, String baseId) {
        if (!configured()) throw fail(503, "KNOWLEDGE_ES_NOT_CONFIGURED");
        if (!valid(ID, tenantId) || !valid(ID, baseId)) throw input();
        // NUL cannot occur in either identifier. Hash the exact case-sensitive values.
        return digest(tenantId + '\0' + baseId);
    }

    private String indexStem(String key) {
        return prefix + "-v2-k" + key + "-d";
    }

    private Projection projection(Scope scope) {
        if (scope == null || !valid(MODEL, scope.modelKey()) || scope.dimensions() < 1
                || scope.dimensions() > 4096) throw input();
        String key = libraryKey(scope.tenantId(), scope.baseId());
        return new Projection(indexStem(key) + scope.dimensions(), digest(scope.tenantId()), key,
                scope.modelKey(), scope.dimensions());
    }

    private static RuntimeException input() {
        return fail(400, "KNOWLEDGE_ES_INVALID_INPUT");
    }

    private static boolean valid(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    private static void checkVector(Scope scope, float[] vector) {
        if (vector == null || vector.length != scope.dimensions()) throw input();
        double square = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) throw input();
            square += (double) value * value;
        }
        if (square < Float.MIN_NORMAL || square > Float.MAX_VALUE) throw input();
    }

    private static byte[] json(Object value) {
        try {
            return JSON.writeValueAsBytes(value);
        } catch (IOException ignored) {
            throw input();
        }
    }

    @Override
    public void put(Scope scope, String generation, List<Item> items) {
        var target = projection(scope);
        String index = target.index();
        if (!valid(GENERATION, generation) || items == null || items.isEmpty()
                || items.size() > KnowledgeEngine.MAX_ENTRIES) throw input();
        // Validate the entire generation before the first network call.
        var seen = new HashSet<Integer>();
        items = new ArrayList<>(items);
        for (Item item : items) {
            if (item == null || item.chunkIndex() < 0 || item.chunkIndex() >= KnowledgeEngine.MAX_ENTRIES
                    || !seen.add(item.chunkIndex()) || item.text() == null || item.text().length() > io.agentstudio.contracts.KnowledgeProtocol.MAX_EXTRACTED_CHARS + 8192)
                throw input();
            checkVector(scope, item.vector());
        }
        ensureMapping(index, target.dimensions());
        var batch = new ByteArrayOutputStream();
        var ids = new ArrayList<String>();
        for (Item item : items) {
            String id = target.id(generation, item.chunkIndex());
            byte[] action = json(Map.of("index", Map.of("_id", id)));
            byte[] doc = json(Map.of("tenant", target.tenant(), "base", target.base(),
                    "model", target.modelKey(), "generation", generation, "chunk", item.chunkIndex(),
                    "text", item.text(), "vector", item.vector()));
            if (!ids.isEmpty() && (ids.size() == MAX_BULK_COUNT || batch.size() + action.length + doc.length + 2 > MAX_BULK_BYTES)) {
                bulk(index, batch.toByteArray(), ids);
                ids.clear();
                batch.reset();
            }
            ids.add(id);
            line(batch, action);
            line(batch, doc);
        }
        bulk(index, batch.toByteArray(), ids);
    }

    private static void line(ByteArrayOutputStream buffer, byte[] value) {
        buffer.writeBytes(value);
        buffer.write('\n');
    }

    private void ensureMapping(String index, int dimensions) {
        String path = "/" + index;
        var state = transport.send("GET", path + "/_mapping", null);
        if (state == null) {
            var keyword = Map.of("type", "keyword");
            var properties = Map.of("tenant", keyword, "base", keyword, "model", keyword,
                    "generation", keyword, "chunk", Map.of("type", "integer"),
                    "text", Map.of("type", "text", "analyzer", "cjk", "similarity", "BM25"),
                    "vector", Map.of("type", "dense_vector", "dims", dimensions,
                            "index", true, "similarity", "cosine"));
            var mapping = Map.of("dynamic", "strict", "properties", properties,
                    "_source", Map.of("excludes", List.of("text", "vector")));
            var created = transport.send("PUT", path, json(Map.of("mappings", mapping)));
            if (created != null) {
                if (!BooleanNode.TRUE.equals(created.get("acknowledged"))
                        || !index.equals(created.path("index").textValue())) throw unavailable(false);
                return;
            }
            // Another uploader created it after the initial lookup. Verify the winner's schema.
            state = transport.send("GET", path + "/_mapping", null);
        }
        if (state == null || state.size() != 1) throw unavailable(true);
        var mapping = state.path(index).path("mappings");
        var fields = mapping.path("properties");
        for (String field : List.of("tenant", "base", "model", "generation")) {
            if (!"keyword".equals(fields.path(field).path("type").textValue())) throw unavailable(true);
        }
        if (!"strict".equals(mapping.path("dynamic").textValue())
                || !"integer".equals(fields.at("/chunk/type").textValue())
                || !"text".equals(fields.at("/text/type").textValue())
                || !"cjk".equals(fields.at("/text/analyzer").textValue())
                || !"BM25".equals(fields.at("/text/similarity").asText("BM25"))
                || !"dense_vector".equals(fields.at("/vector/type").textValue())
                || fields.at("/vector/dims").asInt() != dimensions
                || !BooleanNode.TRUE.equals(fields.at("/vector/index"))
                || !"cosine".equals(fields.at("/vector/similarity").textValue())) throw unavailable(true);
    }

    private void bulk(String index, byte[] payload, List<String> ids) {
        var result = transport.send("POST", "/" + index + "/_bulk?refresh=wait_for", payload);
        var items = result.path("items");
        if (!BooleanNode.FALSE.equals(result.get("errors")) || !items.isArray()
                || items.size() != ids.size()) throw unavailable(false);
        for (int i = 0; i < ids.size(); i++) {
            var item = items.get(i).path("index");
            int status = item.path("status").intValue();
            if (item.has("error") || !item.path("status").isInt() || status != 200 && status != 201
                    || item.has("_shards") && !zero(item.at("/_shards/failed"))
                    || !index.equals(item.path("_index").textValue())
                    || !ids.get(i).equals(item.path("_id").textValue())) throw unavailable(false);
        }
    }

    private static List<?> filters(Projection target, List<String> generations) {
        if (generations == null || generations.isEmpty() || generations.size() > 256
                || generations.stream().anyMatch(g -> !valid(GENERATION, g))
                || new HashSet<>(generations).size() != generations.size()) throw input();
        return List.of(Map.of("term", Map.of("tenant", target.tenant())),
                Map.of("term", Map.of("base", target.base())),
                Map.of("term", Map.of("model", target.modelKey())),
                Map.of("terms", Map.of("generation", generations)));
    }

    @Override
    public Results search(Scope scope, List<String> generations, String query, float[] vector, int limit) {
        var target = projection(scope);
        String index = target.index();
        if (limit < 1 || limit > 100 * io.agentstudio.contracts.KnowledgeProtocol.MAX_VECTOR_LANES || query == null || query.length() > 2048
                || query.isBlank() && vector == null || generations == null) throw input();
        if (generations.isEmpty()) return new Results(List.of(), List.of());
        generations = new ArrayList<>(generations);
        var filter = filters(target, generations);
        var payload = new ByteArrayOutputStream();
        boolean lexical = !query.isBlank();
        if (lexical) {
            var bool = Map.of("filter", filter, "must", Map.of("match", Map.of("text", query)));
            queryLine(payload, limit, "query", Map.of("bool", bool));
        }
        if (vector != null) {
            vector = vector.clone();
            checkVector(scope, vector);
            var knn = Map.of("field", "vector", "query_vector", vector, "k", limit,
                    "num_candidates", Math.max(64, limit * 4),
                    "filter", Map.of("bool", Map.of("filter", filter)));
            queryLine(payload, limit, "knn", knn);
        }
        var replies = transport.send("POST", "/" + index + "/_msearch", payload.toByteArray())
                .path("responses");
        if (!replies.isArray() || replies.size() != (lexical && vector != null ? 2 : 1))
            throw unavailable(true);
        var allowed = Set.copyOf(generations);
        return new Results(
                lexical ? hits(replies.get(0), target, allowed, limit, false) : List.of(),
                vector != null ? hits(replies.get(lexical ? 1 : 0), target, allowed, limit, true)
                        : List.of());
    }

    private static void queryLine(ByteArrayOutputStream payload, int limit, String route, Object query) {
        line(payload, json(Map.of()));
        line(payload, json(Map.of("size", limit, "track_total_hits", false, "_source", FIELDS,
                route, query)));
    }

    private static List<Match> hits(JsonNode response, Projection target, Set<String> allowed,
            int limit, boolean vector) {
        var hits = response.at("/hits/hits");
        if (response.has("error") || !response.path("status").isInt()
                || response.path("status").intValue() != 200
                || !BooleanNode.FALSE.equals(response.get("timed_out"))
                || !zero(response.at("/_shards/failed")) || !hits.isArray() || hits.size() > limit)
            throw unavailable(true);
        var result = new ArrayList<Match>();
        var seen = new HashSet<String>();
        for (var hit : hits) {
            JsonNode source = hit.path("_source");
            String generation = source.path("generation").textValue();
            int chunk = source.path("chunk").intValue();
            String key = hit.path("_id").textValue();
            double score = hit.path("_score").doubleValue();
            // Recheck all scope fields, including the generation, before returning any identifier.
            if (!target.index().equals(hit.path("_index").textValue())
                    || !target.tenant().equals(source.path("tenant").textValue())
                    || !target.base().equals(source.path("base").textValue())
                    || !target.modelKey().equals(source.path("model").textValue())
                    || generation == null || !allowed.contains(generation)
                    || !source.path("chunk").isIntegralNumber() || !source.path("chunk").canConvertToInt()
                    || chunk < 0 || chunk >= KnowledgeEngine.MAX_ENTRIES
                    || !target.id(generation, chunk).equals(key) || !seen.add(key)
                    || !hit.path("_score").isNumber() || !Double.isFinite(score)
                    || score < 0 || vector && score > 1.000001) throw unavailable(true);
            result.add(new Match(generation, chunk, vector ? 2 * Math.min(1, score) - 1 : score));
        }
        return result;
    }

    private static boolean zero(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() == 0;
    }

    @Override
    public void remove(Scope scope, String generation) {
        if (!valid(GENERATION, generation)) throw input();
        removeAll(scope, List.of(generation));
    }

    @Override
    public void removeAll(Scope scope, List<String> generations) {
        var target = projection(scope);
        String index = target.index();
        var filter = filters(target, generations);
        var query = Map.of("query", Map.of("bool", Map.of("filter", filter)));
        var result = transport.send("POST", "/" + index + "/_delete_by_query?refresh=true", json(query));
        if (result == null) return;
        var deleted = result.path("deleted");
        if (!BooleanNode.FALSE.equals(result.get("timed_out")) || !zero(result.path("version_conflicts"))
                || !deleted.isIntegralNumber() || !deleted.canConvertToInt() || deleted.intValue() < 0
                || !result.path("failures").isArray() || !result.path("failures").isEmpty())
            throw unavailable(false);
    }

    @Override
    public void removeBase(String tenantId, String baseId) {
        String stem = indexStem(libraryKey(tenantId, baseId));
        // A library may have no documents left or may have switched embedding dimensions.
        // Discover only this library's mappings. Never use wildcards on a destructive request.
        var mappings = transport.send("GET", "/" + stem + "*/_mapping?allow_no_indices=true"
                + "&expand_wildcards=open,closed&filter_path=*.mappings.properties.vector.dims", null);
        if (mappings == null) return;
        var indexes = new ArrayList<String>();
        var fields = mappings.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            var dims = entry.getValue().at("/mappings/properties/vector/dims");
            if (!dims.isInt() || dims.intValue() < 1 || dims.intValue() > 4096
                    || !entry.getKey().equals(stem + dims.intValue())) throw unavailable(true);
            indexes.add(entry.getKey());
        }
        for (String index : indexes) {
            var result = transport.send("DELETE", "/" + index, null);
            if (result != null && !BooleanNode.TRUE.equals(result.get("acknowledged")))
                throw unavailable(false);
        }
    }
}
