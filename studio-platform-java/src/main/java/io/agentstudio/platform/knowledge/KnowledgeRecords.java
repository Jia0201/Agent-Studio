package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.KnowledgeProtocol;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Space-scoped, encrypted history. Neither the trace writer nor ES availability gates user queries. */
final class KnowledgeRecords implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KnowledgeRecords.class);
    private final KnowledgeStore store;
    private final KnowledgeProtocol.Client<WorkspacePrincipal> client;
    private final ExecutorService writer = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), r -> {
                var thread = new Thread(r, "knowledge-record");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    KnowledgeRecords(KnowledgeStore store, KnowledgeProtocol.Client<WorkspacePrincipal> client) {
        this.store = store;
        this.client = client;
    }

    @Override public void close() {
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException ex) {
            writer.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static String scope(WorkspacePrincipal p) {
        return "kb-record:" + p.tenantId() + ":" + p.workspaceId() + ":";
    }

    private static String partition(long time) {
        return YearMonth.from(Instant.ofEpochMilli(time).atZone(ZoneId.of("Asia/Shanghai"))).toString();
    }

    private static String key(WorkspacePrincipal p, String query) {
        return Passwords.digest(scope(p) + query.strip().toLowerCase(Locale.ROOT));
    }

    private static String clip(String text, int limit) {
        if (text.length() <= limit) return text;
        return text.substring(0,Character.isHighSurrogate(text.charAt(limit-1)) ? limit-1 : limit) + "…";
    }

    private static ObjectNode policy(JsonNode profile) {
        var policy = KnowledgePolicy.retrieval(profile);
        var settings = profile.path("enrichment");
        for (String flag : KnowledgePolicy.QUERY) policy.put(flag, settings.path(flag).asBoolean());
        for (String rule : List.of("rewrite","expand","limit"))
            if (settings.path("queryPolicy").has(rule)) policy.set(rule, settings.path("queryPolicy").get(rule));
        policy.put("modelRerank",profile.has("rerank")).put("revision",profile.path("revision").asText("0"));
        policy.put("elastic",profile.path("elastic").asBoolean());
        return policy;
    }

    private static ObjectNode measurements(JsonNode result, JsonNode trace) {
        var data = JSON.createObjectNode();
        for (String field : List.of("stages","warnings","queryVariants","queryOrigins","timings","usage","counts","thresholds"))
            if (result.has(field)) data.set(field, result.get(field));
        if (trace != null) data.set("trace", trace);
        var hits = data.putArray("hits");
        for (var hit : result.path("hits")) {
            var item = hits.addObject();
            hit.fields().forEachRemaining(pair -> {
                if (pair.getValue().isValueNode()) item.set(pair.getKey(), pair.getValue());
            });
            var chunk = hit.path("chunk");
            var excerpt = item.putObject("chunk");
            for (String field : List.of("index","page","startLine","endLine","chunkId","kind","parentIndex"))
                if (chunk.has(field)) excerpt.set(field,chunk.get(field));
            String content = chunk.path("text").asText();
            int offset = Math.min(content.length(), Math.max(0,chunk.path("matchStart").asInt()));
            excerpt.put("text", (offset>0 ? "…" : "") + clip(content.substring(offset), 600));
        }
        return data;
    }

    void record(WorkspacePrincipal principal, KnowledgeStore.Base base, String source, String query,
            String mode, int limit, long start, JsonNode result, JsonNode trace, Exception failure) {
        try {
            long ms = (System.nanoTime() - start) / 1_000_000;
            long time = System.currentTimeMillis() - ms;
            String month = partition(time);
            String id = id();
            int count = result.path("hits").size();
            String status = failure != null ? "failed" : count > 0 ? "hit" : "empty";
            String label = query.isEmpty() ? "图片检索" : query;
            var preview = JSON.createObjectNode().put("id",id).put("baseId",base.id()).put("source",source)
                    .put("query",clip(label,160)).put("mode",mode).put("status",status).put("time",time)
                    .put("tookMs",ms).put("count",count);
            var detail = measurements(result,trace);
            detail.setAll(preview);
            detail.put("query",label).put("limit",limit);
            detail.set("policy",policy(base.profile()));
            if (failure != null) detail.put("error",failure instanceof Failure && failure.getMessage()!=null
                    && failure.getMessage().matches("KNOWLEDGE_[A-Z_]{1,72}") ? failure.getMessage() : "KNOWLEDGE_UNAVAILABLE");
            var request = JSON.createObjectNode().put("month",month).put("time",time).put("id",id)
                    .put("baseId",base.id()).put("status",status).put("source",source).put("queryKey",key(principal,query));
            String aad = scope(principal) + month + ":" + base.id() + ":" + id;
            writer.execute(() -> {
                try {
                    request.put("summary",store.resources.encrypt(json(preview),aad + ":summary"));
                    request.put("detail",store.resources.encrypt(json(detail),aad + ":detail"));
                    if (!client.invoke("record", principal, request, null).path("saved").asBoolean())
                        LOG.warn("Knowledge recall record not acknowledged");
                } catch (Exception unavailable) {
                    if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                    LOG.warn("Knowledge recall recording unavailable");
                }
            });
        } catch (RuntimeException busy) {
            LOG.warn("Knowledge recall record skipped");
        }
    }

    ObjectNode read(Actor actor, JsonNode input) throws Exception {
        var principal = actor.principal();
        boolean detail = input.has("id");
        boolean range = input.has("from");
        long from = input.path("from").asLong(), to = input.path("to").asLong();
        var request = JSON.createObjectNode();
        if (range) {
            if (from > to) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            request.put("from", from).put("to", to);
        } else request.put("month", input.path("month").asText());
        var allowed = request.putArray("allowed");
        Set<String> visible = new HashSet<>();
        for (var base : store.list(actor,false)) {
            String id = base.path("id").asText();
            if (!input.has("baseId") || id.equals(input.get("baseId").asText())) {
                allowed.add(id);
                visible.add(id);
            }
        }
        if (input.has("baseId") && visible.isEmpty()) throw fail(404,"KNOWLEDGE_BASE_NOT_FOUND");
        for (var field : List.of("id","cursor","source","status","pageSize","offset"))
            if (input.has(field)) request.set(field,input.get(field));
        if (input.has("query")) request.put("queryKey",key(principal,input.path("query").asText()));
        var out = JSON.createObjectNode();
        var list = out.putArray("items");
        if (visible.isEmpty()) {
            if (input.has("pageSize")) out.put("pageSize", input.get("pageSize").asInt()).put("total", 0);
            return out;
        }
        var result = client.invoke("recalls",principal,request,null);
        // An older knowledge service only understands the original cursor and 20-row limit.
        boolean paged = input.has("pageSize") && (result.has("total") || result.has("pageSize"));
        int size = detail ? 1 : paged ? input.get("pageSize").asInt() : 20;
        if (!result.path("items").isArray() || result.path("items").size() > size
                || result.has("pageSize") && !input.path("pageSize").equals(result.get("pageSize")))
            throw fail(502,"KNOWLEDGE_INVALID_RESPONSE");
        if (paged) {
            out.put("pageSize", size);
            var total = result.path("total");
            if (total.isIntegralNumber() && total.canConvertToLong() && total.asLong() >= result.path("items").size())
                out.put("total", total.asLong());
        }
        String field = detail ? "detail" : "summary";
        for (var row : result.path("items")) {
            String base = row.path("baseId").asText();
            String id = row.path("id").asText();
            if (!visible.contains(base) || detail && !input.path("id").asText().equals(id))
                throw fail(403,"KNOWLEDGE_SCOPE_DENIED");
            // The encryption context belongs to the row's original Shanghai calendar partition.
            long time = row.path("time").asLong(-1);
            if (range && (time < from || time > to)) throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
            String month = range ? partition(time) : input.path("month").asText();
            String aad = scope(principal) + month + ":" + base + ":" + id + ":" + field;
            var data = JSON.readTree(store.resources.decrypt(row.path(field).asText(),aad));
            if (!data.isObject() || !id.equals(data.path("id").asText()) || !base.equals(data.path("baseId").asText())
                    || data.path("time").asLong(-1) != time)
                throw fail(502, "KNOWLEDGE_INVALID_RESPONSE");
            if (detail) {
                // Recheck access after the remote read. Never serve deleted or replaced document text.
                var live = store.snapshot(actor,base);
                for (var hit : data.path("hits")) {
                    var doc = live.files().stream().filter(d -> d.id().equals(hit.path("documentId").asText())).findFirst();
                    if (doc.isEmpty() || !doc.get().revision().equals(hit.path("revision").asText())
                            || !KnowledgeProcessing.chunkRevision(live.base(),doc.get()).equals(hit.path("chunkRevision").asText()))
                        ((ObjectNode)hit.path("chunk")).put("text","").put("unavailable",true);
                }
                return (ObjectNode)data;
            }
            list.add(((ObjectNode) data).put("month", month));
        }
        if (detail) throw fail(404,"KNOWLEDGE_RECORD_NOT_FOUND");
        if (result.has("cursor")) out.set("cursor",result.get("cursor"));
        return out;
    }
}
