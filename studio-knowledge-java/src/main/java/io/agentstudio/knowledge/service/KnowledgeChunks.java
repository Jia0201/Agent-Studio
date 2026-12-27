package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.knowledge.service.KnowledgeStore.Base;
import io.agentstudio.knowledge.service.KnowledgeStore.Doc;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Chunk;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;

import java.util.*;

/** Recover bounded parents from adjacent child spans without changing the source coordinates. */
final class KnowledgeChunks {
    private record Parent(int start, String text) {}

    private final Base base;
    private final Map<String,List<Entry>> byFile = new HashMap<>();
    private final Map<Entry,Parent> parents = new HashMap<>();

    KnowledgeChunks(KnowledgeStore.Snapshot snapshot, List<Entry> entries) {
        this.base = snapshot.base();
        for (var entry : entries)
            byFile.computeIfAbsent(entry.documentId(), ignored -> new ArrayList<>()).add(entry);
        for (var list : byFile.values()) {
            var data = snapshot.doc(list.get(0).documentId()).data();
            if (!data.path("parentChild").asBoolean(base.profile().path("parentChild").asBoolean(true))) continue;
            var config = data.path("chunking");
            int budget = config.path("parentSize").asInt(base.profile().at("/chunking/parentSize").asInt(2400));
            int overlap = config.path("overlap").asInt();
            boolean semantic = "semantic".equals(config.path("mode").asText());
            var boundaries = new HashSet<Integer>();
            if (!semantic || list.stream().noneMatch(e -> e.enrichment() != null && e.enrichment().has("parentStart")))
                for (var start : config.path("parentStarts")) boundaries.add(start.asInt());
            int i = 0;
            while (i < list.size()) {
                var first = list.get(i).chunk();
                if (first.table()) { i++; continue; }
                int end = i + 1;
                var text = new StringBuilder(first.text());
                while (end < list.size() && sameSection(first, list.get(end).chunk())) {
                    var next = list.get(end);
                    if (boundaries.contains(end) || next.enrichment() != null && next.enrichment().path("parentStart").asBoolean()) break;
                    String extra = continuation(text, next.chunk().text(), overlap, semantic,
                            list.get(end - 1).chunk().endLine() == next.chunk().startLine());
                    if (text.length() + extra.length() > budget) break;
                    text.append(extra);
                    end++;
                }
                var parent = new Parent(i, text.toString());
                for (; i < end; i++) parents.put(list.get(i), parent);
            }
        }
    }

    private static String continuation(StringBuilder parent, String child, int overlap, boolean semantic, boolean sameLine) {
        int length = Math.min(overlap, Math.min(parent.length(), child.length()));
        if (semantic && length > 0) {
            // Semantic overlap is an exact suffix plus a newline. A suffix can span
            // multiple source lines, so matching just the first line repeats content.
            for (int boundary = child.lastIndexOf('\n', length); boundary > 0;
                    boundary = child.lastIndexOf('\n', boundary - 1)) {
                if (parent.substring(parent.length() - boundary).equals(child.substring(0, boundary)))
                    return child.substring(boundary);
            }
            length = 0;
        }
        if (length > 0 && parent.substring(parent.length() - length).equals(child.substring(0, length)))
            return child.substring(length);
        return sameLine || parent.charAt(parent.length() - 1) == '\n' || child.startsWith("\n")
                ? child : "\n" + child;
    }

    private static boolean sameSection(Chunk a, Chunk b) {
        return !a.table() && !b.table() && a.page() == b.page() && a.heading().equals(b.heading());
    }

    Entry find(Doc file, int index) {
        var entries = byFile.get(file.id());
        if (entries == null || index < 0 || index >= entries.size()) return null;
        return entries.get(index);
    }

    static String passage(Entry entry) {
        var chunk = entry.chunk();
        return entry.filename() + "\n" + (chunk.heading().isBlank() ? "" : chunk.heading() + "\n")
                + chunk.text();
    }

    // Both relevance checks must see the figure that justified recall. Do not feed
    // synthetic questions or generated summaries back as evidence for the answer.
    static String rankingText(Entry entry) {
        return rankingText(entry, "");
    }

    static String rankingText(Entry entry, String query) {
        String source = passage(entry);
        if (entry.chunk().table()) source = TableWindows.evidence(source, query);
        var features = entry.enrichment();
        if (features == null || !features.has("imageCaptions")) return source;
        var text = new StringBuilder(source);
        var captions = features.path("imageCaptions");
        var pictures = features.path("pictures");
        for (int i = 0; i < Math.min(captions.size(), pictures.size()); i++) {
            String caption = captions.path(i).asText("").strip();
            if (caption.isBlank() || !pictures.path(i).isIntegralNumber()) continue;
            if (text.length() + caption.length() + 24 > 7000) break;
            text.append("\n[附图 ").append(i + 1).append(" 识别内容] ").append(caption);
        }
        return text.toString();
    }

    ObjectNode view(Doc doc, Entry entry) {
        ObjectNode out = JSON.valueToTree(entry.chunk());
        if (!"new".equals(doc.id())) {
            String namespace = doc.data().path("chunkSet").asText(doc.id());
            out.put("chunkId", namespace + ":" + (entry.chunk().index() + 1));
        }
        var features = entry.enrichment();
        if (features != null) {
            for (String field : List.of("summary", "entities", "keywords", "times", "faq", "imageCaptions", "enrichmentError")) {
                var value = features.path(field);
                if (value.isArray() && !value.isEmpty() || value.isTextual() && !value.asText().isBlank())
                    out.set(field, value);
            }
            if (!features.path("pictures").isEmpty()) {
                var urls = out.putArray("imageUrls");
                for (var image : features.path("pictures"))
                    urls.add("/api/knowledge-bases/" + base.id() + "/documents/" + doc.id()
                            + "/images/" + image.asInt());
            }
        }
        if (doc.image()) {
            String url = "/api/knowledge-bases/" + base.id() + "/documents/" + doc.id() + "/original";
            out.put("kind", "image").put("imageUrl", url);
            if (KnowledgeProcessing.active(base, doc).path("caption").asBoolean())
                out.put("caption", entry.chunk().text());
            out.put("text", "![图片](" + url + ")");
            return out;
        }
        out.put("kind", "text");
        var parent = parents.get(entry);
        if (parent != null) out.put("parentIndex", parent.start()).put("parentText", parent.text());
        return out;
    }
}
