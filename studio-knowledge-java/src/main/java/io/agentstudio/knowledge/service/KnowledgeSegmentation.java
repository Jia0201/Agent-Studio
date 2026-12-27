package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Chunk;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Semantic boundaries may merge consecutive paragraphs, never cells from different sheets or slides. */
final class KnowledgeSegmentation {
    private KnowledgeSegmentation() {}

    static List<Entry> merge(List<Entry> input, JsonNode config, KnowledgeProcessing model, int batch) throws Exception {
        if (!config.path("mode").asText().equals("semantic") || input.size() < 2
                || input.get(0).filename().toLowerCase(Locale.ROOT).matches(".*\\.(csv|xlsx?|pptx?)$")) return input;
        var boundaries = new java.util.HashSet<Integer>();
        for (var start : config.path("parentStarts")) boundaries.add(start.asInt());
        String separator = config.path("separator").asText("");
        int size = config.path("size").asInt(800);
        int overlap = config.path("overlap").asInt();
        double threshold = config.path("semanticThreshold").asDouble(0.55);
        // Only compare prose. Table rows have explicit boundaries and never enter this model.
        var prose = input.stream().filter(e -> !e.chunk().table()).map(e -> e.chunk().text()).toList();
        if (prose.size() < 2) return input;
        var encoded = model.encode(prose, "", batch, "parse", 5, 14).iterator();
        var vectors = new ArrayList<float[]>(input.size());
        for (var entry : input) vectors.add(entry.chunk().table() ? null : encoded.next());
        List<Entry> result = new ArrayList<>();
        int i = 0;
        while (i < input.size()) {
            boolean startParent = boundaries.contains(i);
            var source = input.get(i);
            Chunk first = source.chunk(), previous = first;
            if (first.table()) {
                result.add(new Entry(source.documentId(), source.filename(), new Chunk(result.size(), first.page(),
                        first.startLine(), first.endLine(), first.heading(), first.text(), true)));
                i++;
                continue;
            }
            StringBuilder text = new StringBuilder(first.text());
            if (overlap > 0 && i > 0 && !startParent && section(first, input.get(i - 1).chunk())
                    && (separator.isEmpty() || !input.get(i - 1).chunk().text().endsWith(separator))) {
                var before = input.get(i - 1).chunk();
                int take = Math.min(Math.min(overlap, before.text().length()), size - text.length() - 1);
                if (take > 0) {
                    int start = before.text().length() - take;
                    if (Character.isLowSurrogate(before.text().charAt(start))) start++;
                    if (start < before.text().length()) {
                        String suffix = before.text().substring(start);
                        text.insert(0, suffix + "\n");
                        int lines = (int) suffix.chars().filter(c -> c == '\n').count();
                        first = new Chunk(first.index(), first.page(), Math.max(before.startLine(), before.endLine() - lines),
                                first.endLine(), first.heading(), first.text());
                    }
                }
            }
            i++;
            while (i < input.size()) {
                var next = input.get(i).chunk();
                if (boundaries.contains(i) || !separator.isEmpty() && previous.text().endsWith(separator)) break;
                if (!section(first, next) || text.length() + next.text().length() + 1 > size) break;
                float[] a = vectors.get(i - 1), b = vectors.get(i);
                if (a.length != b.length) throw fail(409, "KNOWLEDGE_MODEL_CHANGED");
                double cosine = 0;
                for (int j = 0; j < a.length; j++) cosine += (double) a[j] * b[j];
                if (cosine < threshold) break;
                text.append('\n').append(next.text());
                previous = next;
                i++;
            }
            result.add(new Entry(source.documentId(), source.filename(), new Chunk(result.size(),
                    first.page(), first.startLine(), previous.endLine(), first.heading(), text.toString()),
                    startParent ? io.agentstudio.knowledge.KnowledgeSupport.JSON.createObjectNode().put("parentStart", true) : null));
        }
        return result;
    }

    private static boolean section(Chunk left, Chunk right) {
        return !left.table() && !right.table() && left.page() == right.page() && left.heading().equals(right.heading());
    }
}
