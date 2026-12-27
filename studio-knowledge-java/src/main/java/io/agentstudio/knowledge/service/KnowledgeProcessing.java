package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.KnowledgeProtocol.Callback;
import io.agentstudio.knowledge.KnowledgeSupport.Failure;
import io.agentstudio.knowledge.elastic.KnowledgeElastic;
import io.agentstudio.knowledge.elastic.KnowledgeElastic.Scope;
import io.agentstudio.knowledge.engine.KnowledgeEngine;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;
import io.agentstudio.knowledge.service.KnowledgeStore.Base;
import io.agentstudio.knowledge.service.KnowledgeStore.Doc;
import io.agentstudio.knowledge.service.KnowledgeStore.Snapshot;

import java.util.*;

/** Per-request processing. The platform callback authorizes each model and storage operation. */
final class KnowledgeProcessing {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KnowledgeProcessing.class);
    final Callback callback;
    final KnowledgeElastic elastic;
    final KnowledgeVectors vectors;

    // Request-local measurements. Kept outside the public search contract.
    final ObjectNode trace = JSON.createObjectNode();
    private int remainingBytes = 64 * 1024 * 1024;

    KnowledgeProcessing(Callback callback, KnowledgeElastic elastic, KnowledgeVectors vectors) {
        this.callback = callback;
        this.elastic = elastic;
        this.vectors = vectors;
    }

    static JsonNode active(Base base, Doc file) {
        return base.profile().path("enabled").asBoolean() && file.index().has("generation")
                ? file.index() : MissingNode.getInstance();
    }

    static Scope scope(String tenant, String base, JsonNode state) {
        return new Scope(tenant, base, state.path("modelKey").asText(), state.path("dimensions").asInt());
    }

    byte[] read(Doc doc, int count) throws Exception {
        if (count > remainingBytes) throw fail(429, "KNOWLEDGE_INDEX_LIMIT");
        remainingBytes -= count;
        byte[] bytes = callback.call("read-vectors", JSON.createObjectNode().put("doc", doc.id()))
                .path("content").binaryValue();
        if (bytes == null || bytes.length != count) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        return bytes;
    }

    List<Entry> entries(Doc doc) throws Exception {
        var data = callback.call("entries", JSON.createObjectNode().put("doc", doc.id()));
        var list = JSON.treeToValue(data.get("entries"), Entry[].class);
        if (list.length != doc.data().path("chunkCount").asInt()) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        for (int i = 0; i < list.length; i++)
            if (!list[i].documentId().equals(doc.id()) || list[i].chunk().index() != i)
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        return List.of(list);
    }

    String describe(String image) throws Exception {
        var response = callback.call("describe", JSON.createObjectNode().put("image", image));
        return KnowledgePictures.caption(response.path("text").asText());
    }

    List<float[]> embed(List<String> texts, String image) throws Exception {
        return embed(texts, image, false);
    }

    private List<float[]> embed(List<String> texts, String image, boolean segment) throws Exception {
        var input = JSON.createObjectNode().put("image", image);
        if (segment) input.put("segment", true);
        input.set("texts", JSON.valueToTree(texts));
        var result = JSON.treeToValue(callback.call("embed", input).get("vectors"), float[][].class);
        if (result.length != texts.size()) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        return List.of(result);
    }

    double[] rerank(String query, List<String> texts) throws Exception {
        var input = JSON.createObjectNode().put("query", query);
        input.set("texts", JSON.valueToTree(texts));
        var scores = callback.call("rerank", input).path("scores");
        if (!scores.isArray() || scores.size() != texts.size()) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        for (var score : scores)
            if (!score.isNumber() || !Double.isFinite(score.asDouble())) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        return JSON.treeToValue(scores, double[].class);
    }

    void build(String tenant, String workerId, java.util.function.BooleanSupplier stopping) {
        try {
            var begin = callback.call("begin", JSON.createObjectNode().put("workerId", workerId));
            var snapshot = JSON.treeToValue(begin.path("snapshot"), Snapshot.class);
            if (!snapshot.base().tenant().equals(tenant) || snapshot.files().size() != 1)
                throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
            var state = process(snapshot, begin);
            if (stopping.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            var response = callback.call("finish", state);
            if (response.path("published").asBoolean())
                remove(tenant, snapshot.base().id(), snapshot.files().get(0).index());
            else if (response.path("retired").asBoolean()) remove(tenant, snapshot.base().id(), state);
        } catch (Exception failure) {
            String error = failure instanceof Failure && failure.getMessage().matches("KNOWLEDGE_[A-Z_]+")
                    ? failure.getMessage() : "KNOWLEDGE_INDEX_FAILED";
            try {
                boolean shutdown = stopping.getAsBoolean() || failure instanceof InterruptedException
                        || Thread.currentThread().isInterrupted();
                if (shutdown) Thread.interrupted();
                callback.call("fail", JSON.createObjectNode().put("error", error).put("interrupted", shutdown));
            } catch (Exception unavailable) {
                LOG.warn("Knowledge job update unavailable");
            }
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private ObjectNode process(Snapshot snapshot, JsonNode begin) throws Exception {
        String generation = begin.path("generation").asText();
        var saved = begin.path("checkpoint");
        var base = snapshot.base();
        var profile = base.profile();
        var doc = snapshot.files().get(0);
        var entries = entries(doc);
        var originals = entries;
        var state = JSON.createObjectNode().put("generation", generation)
                .put("modelKey", profile.path("modelKey").asText());
        int batch = profile.path("vector").path("batchSize").asInt(10);
        String image = "";
        boolean manual = doc.data().path("manual").asBoolean();
        JsonNode config = doc.data().path("chunking");
        boolean semantic = !manual && "semantic".equals(config.path("mode").asText()) && !doc.image();
        boolean featuresReady = saved.has("featureBytes");
        if (featuresReady) {
            entries = restoredEntries("features", doc.id());
        } else if (semantic) {
            if (saved.has("parseBytes")) entries = restoredEntries("parse", doc.id());
            else {
                entries = KnowledgeSegmentation.merge(entries, config, this, batch);
                var data = JSON.createObjectNode().put("stage", "parse");
                data.set("entries", JSON.valueToTree(entries));
                callback.call("checkpoint", data);
            }
        }
        boolean vision = profile.path("multimodal").asBoolean() && profile.has("vision");
        if (doc.image()) {
            if (!profile.path("multimodal").asBoolean()) throw fail(422, "KNOWLEDGE_MULTIMODAL_REQUIRED");
            if (!saved.has("visionBytes") && !saved.has("vectorBytes")) {
                progress("vision", 15);
                byte[] bytes = callback.call("image", JSON.createObjectNode()).path("content").binaryValue();
                image = KnowledgePictures.prepare(bytes, doc.data().path("mimeType").asText(), true);
            }
            if (vision) {
                String caption;
                if (saved.has("visionBytes")) caption = restore("vision").get("caption").asText();
                else {
                    caption = describe(image);
                    callback.call("checkpoint", JSON.createObjectNode().put("stage","vision").put("caption",caption));
                }
                state.put("caption", caption);
                var first = entries.get(0);
                if (!featuresReady) entries = List.of(new Entry(doc.id(), first.filename(), new KnowledgeEngine.Chunk(
                        0, 0, 1, 1, first.chunk().heading(), caption)));
                image = "";
            }
        }
        var pictures = new HashMap<Integer,ObjectNode>();
        if (!featuresReady && !doc.image() && saved.has("visionBytes")) {
            restore("vision").path("pictures").fields().forEachRemaining(pair ->
                    pictures.put(Integer.parseInt(pair.getKey()), (ObjectNode) pair.getValue()));
        } else if (!featuresReady && vision && !doc.image() && KnowledgeEmbeddedImages.supports(entries.get(0).filename())) {
            progress("vision", 15);
            byte[] original = callback.call("source", JSON.createObjectNode()).path("content").binaryValue();
            KnowledgeEmbeddedImages.extract(entries.get(0).filename(), original, entries, (chunk, url, ordinal, total) -> {
                callback.call("progress", JSON.createObjectNode().put("stage","vision")
                        .put("percent",15 + (ordinal-1)*15/total).put("ordinal",ordinal)
                        .put("total",total).put("chunk",chunk+1));
                String caption = KnowledgePictures.caption(callback.call("describe",
                        JSON.createObjectNode().put("image",url).put("chunk",chunk+1)).path("text").asText());
                byte[] jpeg = Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1));
                int index = callback.call("write-picture", JSON.createObjectNode().put("content", jpeg))
                        .path("index").asInt(-1);
                if (index < 0 || index >= 64) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
                var item = pictures.computeIfAbsent(chunk, ignored -> JSON.createObjectNode());
                item.withArray("pictures").add(index);
                item.withArray("imageCaptions").add(caption);
            });
            var data = JSON.createObjectNode().put("stage", "vision");
            data.set("pictures", JSON.valueToTree(pictures));
            callback.call("checkpoint", data);
        }
        var settings = profile.path("enrichment");
        boolean enrich = image.isEmpty() && List.of("chunkSummary", "keywords", "entities", "times", "faq")
                .stream().anyMatch(k -> settings.path(k).asBoolean());
        if (!featuresReady && (manual || semantic || !pictures.isEmpty() || enrich)) {
            progress("enrichment", 30);
            var context = entries.stream().map(e -> new Entry(e.documentId(), e.filename(), e.chunk(),
                    pictures.get(e.chunk().index()))).toList();
            var derived = KnowledgeEnrichment.enrich(callback, context, settings, n -> progress("enrichment", n));
            var complete = new ArrayList<Entry>();
            for (var entry : entries) {
                int i = entry.chunk().index();
                var item = (ObjectNode) derived.get(i);
                if (pictures.containsKey(i)) item.setAll(pictures.get(i));
                if (semantic && entry.enrichment() != null && entry.enrichment().path("parentStart").asBoolean())
                    item.put("parentStart", true);
                if (manual && originals.get(i).enrichment() instanceof ObjectNode manualValues) {
                    for (var key : List.of("summary", "faq")) if (manualValues.has(key)) item.set(key, manualValues.get(key));
                }
                complete.add(new Entry(entry.documentId(), entry.filename(), entry.chunk(), item));
            }
            entries = complete;
            var payload = JSON.createObjectNode();
            payload.set("entries", JSON.valueToTree(entries));
            callback.call("write-features", payload);
        }
        var stats = KnowledgeIndexes.build(entries);
        state.put("terms", stats.termCount()).put("postings", stats.postingCount())
                .put("normalizedLength", stats.normalizedLength());
        if (!saved.has("vectorBytes")) progress("embedding", 65);
        // Match the caption-only input used by visual queries on legacy libraries.
        // An explicit per-file title selection still takes precedence.
        var vector = profile.path("vector");
        if (doc.image() && !vector.has("includeTitle")) {
            var defaults = JSON.createObjectNode();
            if (vector instanceof ObjectNode configured) defaults.setAll(configured);
            vector = defaults.put("includeTitle", false);
        }
        var projection = KnowledgeProjection.plan(entries, vector, doc.image() && !vision);
        state.put("lanes", projection.lanes());
        if (saved.path("indexed").asBoolean()) return state.put("elastic", true);
        List<float[]> values;
        if (saved.has("vectorBytes")) {
            if (saved.path("lanes").asInt() != projection.lanes()) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            for (String key : List.of("dimensions","vectorBytes")) state.set(key, saved.get(key));
            if (!profile.path("elastic").asBoolean()) return state;
            var resumed = new Doc(doc.id(),doc.revision(),doc.version(),
                    JSON.createObjectNode().put("chunkCount", entries.size()),state);
            values = Arrays.asList(vectors.read(this, resumed, state));
        } else {
            values = projection.encode(this, image, batch);
            vectors.write(callback, state, values);
        }
        if (profile.path("elastic").asBoolean()) {
            progress("index", 90);
            var items = projection.items(entries, values);
            state.put("elastic", true);
            try {
                elastic.put(scope(base.tenant(), base.id(), state), generation, items);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception unavailable) {
                remove(base.tenant(), base.id(), state);
                state.put("elastic", false).put("error", "KNOWLEDGE_ES_UNAVAILABLE");
            }
            if (state.path("elastic").asBoolean())
                callback.call("checkpoint", JSON.createObjectNode().put("stage","index"));
        }
        return state;
    }

    private JsonNode restore(String stage) throws Exception {
        return callback.call("restore", JSON.createObjectNode().put("stage", stage));
    }

    private List<Entry> restoredEntries(String stage, String docId) throws Exception {
        var restored = JSON.treeToValue(restore(stage).path("entries"), Entry[].class);
        if (restored.length == 0 || restored.length > 2048) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        for (int i=0; i<restored.length; i++) {
            if (!docId.equals(restored[i].documentId()) || restored[i].chunk().index() != i)
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        }
        return List.of(restored);
    }

    private void progress(String stage, int percent) throws Exception {
        callback.call("progress", JSON.createObjectNode().put("stage", stage).put("percent", percent));
    }

    List<float[]> encode(List<String> texts, String image, int batch) throws Exception {
        return encode(texts, image, batch, "embedding", 65, 89);
    }

    List<float[]> encode(List<String> texts, String image, int batch, String stage, int start, int end) throws Exception {
        if (batch < 1 || batch > 10) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        int last = start;
        var values = new ArrayList<float[]>();
        for (int i = 0; i < texts.size(); i += batch) {
            var input = texts.subList(i, Math.min(i + batch, texts.size()));
            var result = embed(input, image, stage.equals("parse"));
            if (result.size() != input.size()) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
            for (var vector : result) values.add(KnowledgeVectors.unit(vector));
            int percent = start + (end - start) * values.size() / texts.size();
            if (percent > last && values.size() < texts.size()) {
                progress(stage, percent);
                last = percent;
            }
        }
        return values;
    }

    private void remove(String tenant, String base, JsonNode state) {
        if (!state.path("elastic").asBoolean()) return;
        try {
            elastic.remove(scope(tenant, base, state), state.path("generation").asText());
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Knowledge projection cleanup unavailable");
        }
    }
}
