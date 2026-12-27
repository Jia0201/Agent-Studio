package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;
import io.agentstudio.knowledge.elastic.KnowledgeElastic.Item;

import java.util.ArrayList;
import java.util.List;

/** Each lane uses the same source coordinates. Generated answers are never indexed as evidence. */
record KnowledgeProjection(List<String> texts, int count) {
    static final int STRIDE = 2048;

    static KnowledgeProjection plan(List<Entry> entries, JsonNode options, boolean nativeImage) {
        var texts = new ArrayList<String>();
        boolean multi = options.path("strategy").asText().equals("multi");
        boolean title = options.path("includeTitle").asBoolean(true);
        for (var e : entries) {
            String raw = title ? KnowledgeChunks.passage(e) : e.chunk().text();
            if (nativeImage) texts.add("");
            else if (!multi) texts.add(raw + e.supplement(options));
            else {
                var features = e.enrichment();
                var value = new StringBuilder(raw);
                if (features != null) {
                    if (options.path("includeEntities").asBoolean(true))
                        for (String key : List.of("entities", "keywords", "times"))
                            for (var token : features.path(key)) value.append(' ').append(token.asText());
                    for (var caption : features.path("imageCaptions")) {
                        if (value.length() + caption.asText().length() > 7000) break;
                        value.append('\n').append(caption.asText());
                    }
                }
                texts.add(value.toString());
            }
        }
        if (multi && !nativeImage) {
            if (options.path("includeSummary").asBoolean(true)) appendLane(texts, entries, "/summary");
            if (options.path("includeFaq").asBoolean(true)) {
                appendLane(texts, entries, "/faq/0/question");
                appendLane(texts, entries, "/faq/1/question");
            }
        }
        if (entries.isEmpty() || entries.size() > STRIDE) throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
        return new KnowledgeProjection(texts, entries.size());
    }

    private static void appendLane(List<String> texts, List<Entry> entries, String path) {
        var lane = entries.stream().map(e -> e.enrichment() == null ? "" :
                e.enrichment().at(path).asText("")).toList();
        if (lane.stream().anyMatch(t -> !t.isBlank())) texts.addAll(lane);
    }

    List<float[]> encode(KnowledgeProcessing processing, String image, int batch) throws Exception {
        if (lanes() == 1) return TableWindows.embed(processing, texts, image, batch);
        // Preserve fixed coordinates in the encrypted fallback without embedding missing questions.
        var present = texts.stream().filter(t -> !t.isBlank()).toList();
        var encoded = TableWindows.embed(processing, present, image, batch).iterator();
        var vectors = new ArrayList<float[]>(texts.size());
        for (int i = 0; i < texts.size(); i++)
            vectors.add(texts.get(i).isBlank() ? vectors.get(i % count) : encoded.next());
        return vectors;
    }

    int lanes() { return texts.size() / count; }

    List<Item> items(List<Entry> entries, List<float[]> vectors) {
        var out = new ArrayList<Item>();
        for (int i = 0; i < vectors.size(); i++) {
            int chunk = i % count;
            int lane = i / count;
            var e = entries.get(chunk);
            if (lane != 0 && texts.get(i).isBlank()) continue;
            // BM25 scores each source once. Auxiliary vectors participate only in kNN.
            String lexical = lane == 0 ? KnowledgeChunks.passage(e) + e.supplement() : "";
            out.add(new Item(lane * STRIDE + chunk, lexical, vectors.get(i)));
        }
        return out;
    }
}
