package io.agentstudio.knowledge.service;

import static io.agentstudio.contracts.KnowledgeProtocol.MAX_CHUNK_CHARS;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Windows exist only at the model boundary. A stored table keeps one ID and its full text. */
final class TableWindows {
    private TableWindows() {}

    static List<String> split(String text) {
        if (text.length() <= MAX_CHUNK_CHARS) return List.of(text);
        var windows = new ArrayList<String>();
        for (int start = 0; start < text.length();) {
            int end = Math.min(start + MAX_CHUNK_CHARS, text.length());
            if (end < text.length()) {
                int row = text.substring(start, end).lastIndexOf('\n');
                if (row > 0) end = start + row + 1;
                if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            }
            String value = text.substring(start, end);
            if (!value.isBlank()) windows.add(value);
            start = end;
        }
        return windows;
    }

    static List<float[]> embed(KnowledgeProcessing processing, List<String> texts, String image, int batch)
            throws Exception {
        if (texts.stream().noneMatch(t -> t.length() > MAX_CHUNK_CHARS)) return processing.encode(texts, image, batch);
        var parts = texts.stream().map(TableWindows::split).toList();
        var embeddings = processing.encode(parts.stream().flatMap(List::stream).toList(), image, batch).iterator();
        var result = new ArrayList<float[]>(texts.size());
        for (var group : parts) {
            if (group.size() == 1) {
                result.add(embeddings.next());
                continue;
            }
            float[] pooled = null;
            for (String part : group) {
                float[] unit = embeddings.next();
                if (pooled == null) pooled = new float[unit.length];
                if (unit.length != pooled.length) throw fail(409, "KNOWLEDGE_MODEL_CHANGED");
                for (int i = 0; i < unit.length; i++) pooled[i] += unit[i] * part.length();
            }
            result.add(KnowledgeVectors.unit(pooled));
        }
        return result;
    }

    private static final Pattern WORDS = Pattern.compile("[a-z0-9]+(?:[-._/][a-z0-9]+)*|[\\p{IsHan}]{1,2}");

    // Prefer the window containing the queried identifier or most matching terms for a bounded ranker.
    static String bestWindow(String source, String query) {
        if (source.length() <= MAX_CHUNK_CHARS) return source;
        String q = query.strip().toLowerCase(Locale.ROOT);
        var terms = WORDS.matcher(q).results().map(m -> m.group()).distinct().limit(32).toList();
        int best = -1;
        String evidence = "";
        for (String part : split(source)) {
            String lower = part.toLowerCase(Locale.ROOT);
            int score = !q.isEmpty() && lower.contains(q) ? 10000 : 0;
            for (String term : terms) if (lower.contains(term)) score += Math.min(64, term.length());
            if (score > best) {
                evidence = part;
                best = score;
            }
        }
        return evidence;
    }

    static String evidence(String source, String query) {
        String evidence = bestWindow(source, query);
        if (source.startsWith(evidence)) return evidence;
        int end = Math.min(source.length(), 256);
        if (Character.isHighSurrogate(source.charAt(end - 1))) end--;
        return source.substring(0, end) + "\n…\n" + evidence;
    }
}
