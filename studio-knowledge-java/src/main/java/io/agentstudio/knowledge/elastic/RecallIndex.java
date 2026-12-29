package io.agentstudio.knowledge.elastic;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Calendar partitions for execution history, separate from document projections.
 * Only the gateway can decrypt the two payloads. Routing is not an authorization filter. */
final class RecallIndex {
    private static final int LEGACY_SIZE = 20;
    private static final int RESULT_WINDOW = 10_000;
    private final ElasticTransport transport;
    private final String prefix;
    private final Set<String> initialized = ConcurrentHashMap.newKeySet();

    RecallIndex(ElasticTransport transport, String prefix) {
        this.transport = transport;
        this.prefix = prefix + "-recall-v1-";
    }

    private void ensure(String path) throws Exception {
        if (initialized.contains(path)) return;
        var fields = JSON.createObjectNode();
        for (var key : List.of("scope", "id", "baseId", "source", "status", "queryKey"))
            fields.putObject(key).put("type", "keyword");
        fields.putObject("time").put("type", "date").put("format", "epoch_millis");
        for (var key : List.of("summary","detail"))
            fields.putObject(key).put("type", "keyword").put("index", false).put("doc_values", false);
        var mapping = Map.of("dynamic", "strict", "_routing", Map.of("required", true), "properties", fields);
        var created = transport.send("PUT", path, JSON.writeValueAsBytes(Map.of(
                "settings", Map.of("number_of_shards", 3, "auto_expand_replicas", "0-1"), "mappings", mapping)));
        if (created == null || !created.path("acknowledged").asBoolean()) {
            var current = transport.send("GET", path + "/_mapping", null);
            if (current == null || !current.path(path.substring(1)).path("mappings")
                    .at("/_routing/required").asBoolean()) throw ElasticTransport.unavailable(true);
        }
        initialized.add(path);
    }

    private static YearMonth partition(long epoch) {
        return YearMonth.from(Instant.ofEpochMilli(epoch).atZone(ZoneId.of("Asia/Shanghai")));
    }

    // Let ES merge overlapping partitions in one sorted search, so a page has one stable cursor.
    private String rangePath(long from, long to) {
        var names = new StringJoiner(",", "/", "");
        var last = partition(to);
        for (var month = partition(from); !month.isAfter(last); month = month.plusMonths(1)) {
            names.add(prefix + month);
            // Bound HTTP request-line size for multi-year queries. The time filter still applies.
            if (names.length() > 3000) return "/" + prefix + "*";
        }
        return names.toString();
    }

    JsonNode handle(String scope, boolean write, JsonNode input) throws Exception {
        boolean paged = input.has("pageSize");
        int size = paged ? input.path("pageSize").asInt() : LEGACY_SIZE;
        int offset = input.path("offset").asInt();
        if (paged && (write || input.has("id") || !input.get("pageSize").isIntegralNumber()
                || !input.get("pageSize").canConvertToInt() || !Set.of(12, 24, 48).contains(size)))
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        // One extra hit determines whether a search_after cursor is available.
        if (input.has("offset") && (!paged || input.has("cursor") || !input.get("offset").isIntegralNumber()
                || !input.get("offset").canConvertToInt() || offset < 0 || offset >= RESULT_WINDOW - size
                || offset % size != 0)) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        boolean range = input.has("from") || input.has("to");
        long from = input.path("from").asLong(-1), to = input.path("to").asLong(-1);
        String path;
        if (range) {
            if (write || input.has("id") || input.has("month") || !input.path("from").isIntegralNumber()
                    || !input.path("to").isIntegralNumber() || from < 0 || to < from || to > 4_102_415_999_999L)
                throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            path = rangePath(from, to);
        } else {
            String month = input.path("month").asText();
            if (!month.matches("20[0-9]{2}-(0[1-9]|1[0-2])")) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            path = "/" + prefix + month;
        }
        if (write) {
            ensure(path);
            var row = JSON.createObjectNode().put("scope", scope);
            for (String key : List.of("time","id","baseId","status","source","queryKey","summary","detail"))
                row.set(key, input.required(key));
            var header = Map.of("create", Map.of("_id", input.path("id").asText(), "routing", scope));
            String body = JSON.writeValueAsString(header) + "\n" + JSON.writeValueAsString(row) + "\n";
            var result = transport.send("POST", path + "/_bulk?refresh=false",
                    body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (result.path("errors").asBoolean(true) || result.at("/items/0/create/status").asInt() != 201)
                throw ElasticTransport.unavailable(false);
            return JSON.createObjectNode().put("saved", true);
        }

        var out = JSON.createObjectNode();
        if (paged) out.put("pageSize", size).put("total", 0);
        var rows = out.putArray("items");
        var allowed = input.path("allowed");
        if (!allowed.isArray() || allowed.isEmpty()) return out;
        boolean detail = input.has("id");
        var search = JSON.createObjectNode().put("track_total_hits", paged).put("size", detail ? 1 : size+1);
        if (offset > 0) search.put("from", offset);
        search.putArray("_source").add("id").add("baseId").add("time").add(detail ? "detail" : "summary");
        var filters = search.putObject("query").putObject("bool").putArray("filter");
        filters.addObject().putObject("term").put("scope", scope);
        filters.addObject().putObject("terms").set("baseId", allowed);
        if (range) filters.addObject().putObject("range").putObject("time").put("gte", from).put("lte", to);
        for (String key : List.of("id","source","status","queryKey"))
            if (input.has(key)) filters.addObject().putObject("term").set(key, input.get(key));
        var sort = search.putArray("sort");
        sort.addObject().put("time", "desc");
        sort.addObject().put("id", "desc");
        if (input.has("cursor")) {
            String cursor = input.get("cursor").asText();
            if (!cursor.matches("[0-9]{13}_[a-f0-9-]{36}")) throw fail(400,"KNOWLEDGE_INVALID_REQUEST");
            search.putArray("search_after").add(Long.parseLong(cursor.substring(0,13))).add(cursor.substring(14));
        }
        String params = range ? "&ignore_unavailable=true&allow_no_indices=true&allow_partial_search_results=false" : "";
        var result = transport.send("POST", path + "/_search?routing=" + scope + params, JSON.writeValueAsBytes(search));
        if (result == null) return out;
        if (!result.at("/hits/hits").isArray() || result.at("/_shards/failed").asInt() > 0
                || result.path("timed_out").asBoolean()) throw ElasticTransport.unavailable(true);
        if (paged) {
            var total = result.at("/hits/total");
            var count = total.path("value");
            // A lower bound must never be shown as the last page.
            if ("eq".equals(total.path("relation").asText()) && count.isIntegralNumber()
                    && count.canConvertToLong() && count.asLong() >= result.at("/hits/hits").size())
                out.put("total", count.asLong());
            else out.remove("total");
        }
        for (var item : result.at("/hits/hits")) {
            if (rows.size() == size) {
                var last = rows.get(size-1);
                out.put("cursor", last.path("time").asLong() + "_" + last.path("id").asText());
                break;
            }
            rows.add(item.required("_source"));
        }
        return out;
    }
}
