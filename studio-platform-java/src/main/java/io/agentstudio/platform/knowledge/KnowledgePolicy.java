package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.identity.Passwords;
import java.util.List;

/** Persist model references only on the platform. Query controls never invalidate a stored vector. */
final class KnowledgePolicy {
    static final List<String> MODELS = List.of("embedding", "vision", "rerank", "generation");
    static final List<String> SETTINGS = List.of("retrieval", "chunking", "vector", "enrichment");
    static final List<String> BUILD = List.of("chunkSummary", "entities", "keywords", "times", "faq");
    static final List<String> QUERY = List.of("queryRewrite", "queryExpand", "queryDecompose", "semanticConfirm");

    private KnowledgePolicy() {}

    static boolean enabled(JsonNode profile, List<String> flags) {
        return flags.stream().anyMatch(key -> profile.path("enrichment").path(key).asBoolean());
    }

    static boolean usesSummary(JsonNode profile) {
        var settings = profile.path("enrichment");
        return profile.path("enabled").asBoolean() && profile.has("generation")
                && (settings.path("queryRewrite").asBoolean() || settings.path("queryExpand").asBoolean());
    }

    // Only suggest a deployment before the first save. An explicit false is always authoritative.
    static void queryDefaults(KnowledgeStore.Base base, ObjectNode target, List<KnowledgeModels.Option> models) {
        if (!base.config().path("autoQueryDefaults").asBoolean() || base.profile().has("revision")
                || models.stream().noneMatch(KnowledgeModels.Option::embedding)) return;
        var chat = models.stream().filter(KnowledgeModels.Option::chat).findFirst();
        if (chat.isEmpty()) return;
        var flags = target.withObject("/enrichment");
        for (var key : List.of("queryRewrite", "queryExpand"))
            if (!flags.has(key)) flags.put(key, true);
        if (!flags.path("queryRewrite").asBoolean() && !flags.path("queryExpand").asBoolean()) return;
        if (!target.has("generation"))
            target.putObject("generation").put("id", chat.get().id()).put("version", chat.get().version());
        if (!flags.has("queryPolicy"))
            flags.putObject("queryPolicy").put("rewrite","auto").put("expand","auto").put("limit",2);
    }

    // Both the UI and the private service must see the same effective policy for legacy records.
    static ObjectNode retrieval(JsonNode profile) {
        ObjectNode policy = profile.path("retrieval").isObject()
                ? profile.get("retrieval").deepCopy() : JSON.createObjectNode();
        if (policy.path("faqMin").asDouble() > 1) policy.put("faqMin", 0);
        // An old raw floor above 1 has no query-independent relative equivalent.
        if (policy.path("bm25Min").asDouble() > 1) policy.put("bm25Min", 0);
        if (profile.has("rerank")) policy.put("fusion", "weighted");
        return policy;
    }

    // Search and save share a revision check. Only the platform supplies the validated grant owner.
    static ObjectNode withRetrieval(JsonNode profile, JsonNode input, String actorId) {
        if (!profile.path("revision").asText("0").equals(input.path("profileRevision").asText()))
            throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
        ObjectNode next = profile.isObject() ? profile.deepCopy() : JSON.createObjectNode().put("enabled", false);
        if (input.has("retrieval")) {
            var settings = retrieval(profile).setAll((ObjectNode) input.get("retrieval"));
            if (profile.has("rerank") && "rrf".equals(settings.path("fusion").asText()))
                throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            next.set("retrieval", settings);
        }
        if (input.has("queryProcessing")) {
            var query = input.get("queryProcessing");
            var flags = next.withObject("/enrichment");
            if (query.has("generation")) {
                // Old documents used the same pin for building and querying. Keep their build inputs.
                if (!profile.has("legacyBuild") && enabled(profile, BUILD)) {
                    var build = next.putObject("legacyBuild");
                    for (String field : List.of("owner","generation","enrichment")) build.set(field, profile.get(field));
                }
                next.set("generation", query.get("generation"));
                next.put("queryOwner", actorId);
            }
            for (String name : QUERY) flags.set(name, query.required(name));
            if (!flags.has("queryPolicy"))
                flags.putObject("queryPolicy").put("rewrite","auto").put("expand","auto").put("limit",2);
        }
        validate(next, next.path("enabled").asBoolean());
        return next;
    }

    static void validate(JsonNode p, boolean enhanced) {
        if (!enhanced && ("vector".equals(mode(p)) || p.at("/retrieval/semanticWeight").asDouble() == 1))
            throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        var chunk = p.path("chunking");
        if (chunk.path("minSize").asInt() > chunk.path("size").asInt(800) / 2
                || chunk.path("overlap").asInt() > chunk.path("size").asInt(800) / 2)
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        if (chunk.has("headingLevel") && (!"paragraph".equals(chunk.path("mode").asText())
                || chunk.path("headingLevel").asInt() < 1 || chunk.path("headingLevel").asInt() > 6)
                || chunk.has("rowsPerChunk") && (!"rows".equals(chunk.path("tableMode").asText())
                || chunk.path("rowsPerChunk").asInt() < 1 || chunk.path("rowsPerChunk").asInt() > 1000)
                || p.path("parentChild").asBoolean() && chunk.path("size").asInt(800) > chunk.path("parentSize").asInt(2400))
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        if (chunk.path("mode").asText().equals("semantic") && !enhanced)
            throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        if (p.path("retrieval").path("rerankMin").asDouble() > 0 && !p.has("rerank"))
            throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        if ((enabled(p, BUILD) || enabled(p, QUERY)) && (!enhanced || !p.has("generation"))
                || !enhanced && p.has("generation")) throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
    }

    static String modelKey(ObjectNode p) {
        String base = p.path("owner").asText() + ":" + KnowledgeProcessing.ref(p, "embedding")
                + ":" + KnowledgeProcessing.ref(p, "vision") + ":" + p.path("multimodal").asBoolean();
        // Use canonical order and effective defaults, independent of JSON field order.
        var build = JSON.createObjectNode();
        var chunk = p.path("chunking");
        if (!chunk.path("mode").asText("auto").equals("auto")) build.put("mode", chunk.path("mode").asText());
        if (chunk.path("size").asInt(800) != 800) build.put("size", chunk.path("size").asInt());
        if (chunk.path("overlap").asInt() != 0) build.put("overlap", chunk.path("overlap").asInt());
        if (!chunk.path("separator").asText("").isEmpty()) build.set("separator", chunk.get("separator"));
        if (chunk.path("mode").asText().equals("semantic") || chunk.path("semanticThreshold").asDouble(0.55) != 0.55)
            build.put("semanticThreshold", chunk.path("semanticThreshold").asDouble(0.55));
        for (String key : List.of("headingLevel", "tableMode", "rowsPerChunk"))
            if (chunk.has(key)) build.set(key, chunk.get(key));
        if ("multi".equals(p.path("vector").path("strategy").asText())) build.put("multi", true);
        if (enabled(p, BUILD)) {
            build.put("chunkFeatures", 2);
            build.put("generator", KnowledgeProcessing.ref(p, "generation").toString());
            for (String field : BUILD)
                if (p.path("enrichment").path(field).asBoolean()) build.put(field, true);
        }
        for (String field : List.of("includeTitle", "includeSummary", "includeFaq", "includeEntities"))
            if (!p.path("vector").path(field).asBoolean(true)) build.put(field, false);
        return Passwords.digest(base + (build.isEmpty() ? "" : ":" + build));
    }

    // A file can override only its build settings. Library grants, model key and search stay pinned.
    static ObjectNode effective(JsonNode profile, JsonNode file) {
        var result = JSON.createObjectNode();
        if (profile.isObject()) result.setAll((ObjectNode) profile);
        var plan = file.path("processing");
        if (!plan.isObject() && profile.has("legacyBuild")) {
            result.set("generation", profile.at("/legacyBuild/generation"));
            result.set("enrichment", profile.at("/legacyBuild/enrichment"));
        }
        if (plan.isObject()) {
            for (var key : List.of("chunking", "vector", "parentChild", "multimodal", "enrichment",
                    "segmentation", "generation", "vision")) {
                result.remove(key);
                if (plan.has(key)) result.set(key, plan.get(key));
            }
        }
        return result;
    }

    static String mode(JsonNode profile) {
        return profile.at("/retrieval/mode").asText("hybrid");
    }

    static ObjectNode chunking(JsonNode profile, JsonNode file) {
        var cfg = JSON.createObjectNode();
        profile = effective(profile, file);
        if (profile.path("chunking").isObject()) cfg.setAll((ObjectNode) profile.get("chunking"));
        if (file.has("chunkMode")) cfg.set("mode", file.get("chunkMode"));
        return cfg;
    }

    static int topK(JsonNode profile, int fallback) {
        return profile.path("retrieval").path("topK").asInt(fallback);
    }
}
