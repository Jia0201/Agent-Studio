package io.agentstudio.knowledge.service;

import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Bounded background for the query generator. Never a search route, a passage or a trace field. */
final class KnowledgeQueryContext {
    private static final int MAX = 2000;
    private static final Pattern SPACE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Z}]+");
    private static final Pattern SEPARATORS = Pattern.compile("[\\p{P}\\p{Z}\\s]+");
    private final String summary;
    private final String compact;

    private KnowledgeQueryContext(String summary) {
        this.summary = summary;
        this.compact = compact(summary);
    }

    static KnowledgeQueryContext of(String provided, List<Entry> entries) {
        String supplied = clip(provided, MAX);
        if (!supplied.isEmpty() || entries.isEmpty()) return new KnowledgeQueryContext(supplied);

        // Only the already authorized, filtered snapshot is available. Sample across documents
        // and sections instead of letting the first long file consume the entire prompt budget.
        var grouped = new LinkedHashMap<String, List<Entry>>();
        for (var entry : entries)
            grouped.computeIfAbsent(entry.documentId(), ignored -> new ArrayList<>()).add(entry);
        var docs = List.copyOf(grouped.values());
        int count = Math.min(20, docs.size());
        int perDoc = MAX / count - 1;
        var result = new StringBuilder();
        for (int i = 0; i < count; i++) {
            var doc = docs.get(sample(i, count, docs.size()));
            String title = clip(doc.get(0).filename(), Math.min(60, perDoc / 4));
            int samples = Math.min(doc.size(), Math.min(5, Math.max(1, perDoc / 100)));
            int perChunk = (perDoc - title.length()) / samples - 1;
            result.append(title);
            for (int j = 0; j < samples; j++)
                result.append(' ').append(excerpt(doc.get(sample(j, samples, doc.size())), perChunk));
            result.append('\n');
        }
        return new KnowledgeQueryContext(result.toString().strip());
    }

    private static int sample(int index, int count, int size) {
        return count == 1 ? 0 : index * (size - 1) / (count - 1);
    }

    private static String excerpt(Entry entry, int budget) {
        String heading = clip(entry.chunk().heading(), Math.min(48, budget / 3));
        String tags = "", summary = "";
        var annotations = entry.enrichment();
        if (annotations != null) {
            StringBuilder keywords = new StringBuilder();
            for (var item : annotations.path("keywords")) {
                if (keywords.length() >= 64) break;
                keywords.append(item.asText("")).append(' ');
            }
            tags = clip(keywords.toString(), Math.min(64, budget / 4));
            summary = clip(annotations.path("summary").asText(""), 160);
        }
        if (summary.isEmpty() && tags.isEmpty()) summary = clip(entry.chunk().text(), Math.min(140, budget));
        return clip(String.join(" ", heading, tags, summary), budget);
    }

    private static String clip(String value, int limit) {
        int end = Math.min(value.length(), limit);
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return SPACE.matcher(value.substring(0, end)).replaceAll(" ").strip();
    }

    String summary() { return summary; }

    private static String compact(String value) {
        return SEPARATORS.matcher(value).replaceAll("").toLowerCase(Locale.ROOT);
    }

    // Keep domain terms usable while rejecting direct model echoes of the background.
    boolean copied(String term, String source) {
        if (compact.isEmpty()) return false;
        String text = compact(term), original = compact(source);
        if (text.contains(compact) && !original.contains(compact)) return true;
        for (int i = 0; i + 14 <= text.length(); i++) {
            String span = text.substring(i, i + 14);
            if (compact.contains(span) && !original.contains(span)) return true;
        }
        return false;
    }
}
