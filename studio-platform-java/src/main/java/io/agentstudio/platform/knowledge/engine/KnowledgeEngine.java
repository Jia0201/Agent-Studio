package io.agentstudio.platform.knowledge.engine;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Immutable index of a caller-authorized set of document versions. Query state is local to each
 * search.
 */
public final class KnowledgeEngine {
    public static final int MAX_FILE_BYTES = 50 * 1024 * 1024;
    public static final int MAX_ENTRIES = 16_384;
    public static final int MAX_TERMS = 500_000;
    public static final int MAX_POSTINGS = 8_000_000;
    public static final int MAX_NORMALIZED_LENGTH = 20_000_000;
    private static final Pattern CODE =
            Pattern.compile("第[一二三四五六七八九十百千万〇零0-9]{1,16}[章节条款]|[a-z0-9]++(?:[-_.][a-z0-9]++)*+");
    private static final double K1 = 1.2;
    private static final double B = .75;
    private static final int RRF_K = 60;

    /**
     * Lines are inclusive and page-local for PDF, global otherwise. Only the chunk index is
     * zero-based.
     */
    public record Chunk(
            int index, int page, int startLine, int endLine, String heading, String text) {
        public Chunk {
            if (index < 0
                    || page < 0
                    || startLine < 1
                    || endLine < startLine
                    || heading == null
                    || heading.length() > 200
                    || text == null
                    || text.isBlank()
                    || text.length() > 800)
                throw new IllegalArgumentException("KNOWLEDGE_FILE_INVALID");
        }

        @Override
        public String toString() {
            return "Chunk[index=" + index + ", page=" + page + "]";
        }
    }

    public record Entry(String documentId, String filename, Chunk chunk) {
        public Entry {
            if (documentId == null
                    || documentId.isBlank()
                    || filename == null
                    || filename.isBlank()
                    || filename.length() > 255
                    || chunk == null) throw new IllegalArgumentException("KNOWLEDGE_FILE_INVALID");
        }

        @Override
        public String toString() {
            return "Entry[chunk=" + chunk + "]";
        }
    }

    /** Ranks start at one. Zero denotes no candidate on that route. */
    public record Hit(
            Entry entry,
            double score,
            double bm25,
            double similarity,
            int lexicalRank,
            int characterRank,
            boolean exact) {}

    public static List<Chunk> parse(String filename, byte[] data) {
        return KnowledgeParser.parse(filename, data);
    }

    private final List<Entry> entries;
    private final Map<String, Posting> index = new HashMap<>();
    private final String[] normalized;
    private final int[][] characters;
    private final double[] lengthPenalty;
    private final int postingCount;
    private final int normalizedLength;

    public KnowledgeEngine(List<Entry> entries) {
        if (entries == null || entries.size() > MAX_ENTRIES)
            throw new IllegalArgumentException("KNOWLEDGE_INDEX_LIMIT");
        this.entries = List.copyOf(entries);
        int n = entries.size();
        normalized = new String[n];
        characters = new int[n][];
        lengthPenalty = new double[n];

        long total = 0;
        int normalizedLength = 0;
        int postings = 0;
        for (int i = 0; i < n; i++) {
            Entry entry = this.entries.get(i);
            Chunk chunk = entry.chunk;
            normalized[i] = normalize(entry.filename + "\n" + chunk.heading + "\n" + chunk.text);
            normalizedLength += normalized[i].length();
            if (normalizedLength > MAX_NORMALIZED_LENGTH)
                throw new IllegalArgumentException("KNOWLEDGE_INDEX_LIMIT");
            characters[i] = compact(normalized[i]);
            Map<String, Integer> frequencies = terms(normalized[i]);
            postings += frequencies.size();
            if (postings > MAX_POSTINGS) throw new IllegalArgumentException("KNOWLEDGE_INDEX_LIMIT");
            for (var term : frequencies.entrySet()) {
                index.computeIfAbsent(term.getKey(), unused -> new Posting())
                        .add(i, term.getValue());
                lengthPenalty[i] += term.getValue();
            }
            if (index.size() > MAX_TERMS) throw new IllegalArgumentException("KNOWLEDGE_INDEX_LIMIT");
            total += (int) lengthPenalty[i];
        }

        this.postingCount = postings;
        this.normalizedLength = normalizedLength;
        double avg = Math.max(1.0, (double) total / Math.max(1, n));
        for (int i = 0; i < n; i++) lengthPenalty[i] = K1 * (1 - B + B * lengthPenalty[i] / avg);
    }

    public List<Entry> entries() {
        return entries;
    }

    /** Summing per-file vocabulary sizes gives a conservative upper bound for the whole library. */
    public int termCount() {
        return index.size();
    }

    public int postingCount() {
        return postingCount;
    }

    public int normalizedLength() {
        return normalizedLength;
    }

    public List<Hit> search(String query, boolean hybrid, int limit) {
        if (query == null || query.isBlank() || query.length() > 2048 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("KNOWLEDGE_QUERY_INVALID");
        int n = entries.size();
        if (n == 0) return List.of();
        String q = normalize(query.strip());
        // An exact product identifier or numbered clause constrains the results. A comparison
        // between two products can legitimately need two different documents.
        List<String> codes =
                CODE.matcher(q)
                        .results()
                        .map(m -> m.group())
                        .filter(
                                code ->
                                        code.startsWith("第")
                                                || (code.chars().anyMatch(Character::isDigit)
                                                        && (code.equals(q)
                                                                || code.chars()
                                                                        .anyMatch(
                                                                                Character
                                                                                        ::isLetter))))
                        .distinct()
                        .toList();
        var grams = hybrid ? new CharacterCoverage(compact(q)) : null;
        double[] lexical = new double[n];
        for (String key : terms(q).keySet()) {
            Posting posting = index.get(key);
            if (posting != null) posting.score(lexical, lengthPenalty);
        }
        boolean[] exact = new boolean[n];
        double[] similarities = new double[n];
        var words = new ArrayList<Integer>();
        var nearby = new ArrayList<Integer>();
        for (int i = 0; i < n; i++) {
            if (!codes.isEmpty() && !matchesAny(normalized[i], codes)) continue;
            exact[i] = containsLiteral(normalized[i], q);
            if (exact[i] || lexical[i] > 0) words.add(i);
            if (hybrid) {
                similarities[i] = exact[i] ? 1 : grams.score(characters[i]);
                if (similarities[i] > 0) nearby.add(i);
            }
        }
        Comparator<Integer> tie =
                Comparator.comparing((Integer i) -> entries.get(i).documentId)
                        .thenComparingInt(i -> entries.get(i).chunk.index);
        words.sort(
                Comparator.comparing((Integer i) -> exact[i])
                        .thenComparingDouble(i -> lexical[i])
                        .reversed()
                        .thenComparing(tie));
        nearby.sort(
                Comparator.comparingDouble((Integer i) -> similarities[i])
                        .thenComparing(i -> exact[i])
                        .thenComparingDouble(i -> lexical[i])
                        .reversed()
                        .thenComparing(tie));
        // Keep both top lists independent; the candidate pool is wider than the final context.
        int depth = Math.max(32, limit * 4);
        int[] lexicalRank = ranks(words, n, depth), characterRank = ranks(nearby, n, depth);
        var hits = new ArrayList<Hit>();
        for (int i = 0; i < n; i++) {
            int a = lexicalRank[i], b = characterRank[i];
            if (a == 0 && b == 0) continue;
            double score = (rrf(a) + rrf(b)) / (hybrid ? 2 : 1);
            hits.add(new Hit(entries.get(i), score, lexical[i], similarities[i], a, b, exact[i]));
        }
        hits.sort(
                Comparator.comparingDouble(Hit::score)
                        .thenComparing(Hit::exact)
                        .thenComparingDouble(Hit::bm25)
                        .reversed()
                        .thenComparing(h -> h.entry.documentId)
                        .thenComparingInt(h -> h.entry.chunk.index));
        return List.copyOf(hits.subList(0, Math.min(limit, hits.size())));
    }

    private static int[] ranks(List<Integer> order, int n, int depth) {
        int[] result = new int[n];
        for (int i = 0; i < Math.min(order.size(), depth); i++) result[order.get(i)] = i + 1;
        return result;
    }

    private static double rrf(int rank) {
        return rank == 0 ? 0 : (RRF_K + 1.0) / (RRF_K + rank);
    }

    private static boolean matchesAny(String body, List<String> codes) {
        for (String code : codes) if (containsLiteral(body, code)) return true;
        return false;
    }

    private static int[] compact(String text) {
        return text.codePoints().filter(Character::isLetterOrDigit).toArray();
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static boolean asciiWord(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean containsLiteral(String body, String q) {
        // A-12 is distinct from A-123. Chinese text does not require whitespace boundaries.
        for (int at = body.indexOf(q); at >= 0; at = body.indexOf(q, at + 1)) {
            int end = at + q.length();
            if (at > 0 && asciiWord(q.charAt(0)) && asciiWord(body.charAt(at - 1))) continue;
            if (end < body.length()
                    && asciiWord(q.charAt(q.length() - 1))
                    && asciiWord(body.charAt(end))) continue;
            return true;
        }
        return false;
    }

    private static boolean cjk(int cp) {
        return switch (Character.UnicodeScript.of(cp)) {
            case HAN, HIRAGANA, KATAKANA, HANGUL -> true;
            default -> false;
        };
    }

    /** Overlapping CJK bigrams, isolated ideographs, and other letter/digit runs. */
    private static Map<String, Integer> terms(String text) {
        Map<String, Integer> frequencies = new LinkedHashMap<>();
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int begin = i;
            i += Character.charCount(cp);
            if (!Character.isLetterOrDigit(cp)) continue;
            if (cjk(cp)) {
                int left = begin;
                while (i < text.length() && cjk(text.codePointAt(i))) {
                    int right = i;
                    i += Character.charCount(text.codePointAt(i));
                    frequencies.merge(text.substring(left, i), 1, Integer::sum);
                    left = right;
                }
                if (left != begin) continue;
            } else {
                while (i < text.length()) {
                    int next = text.codePointAt(i);
                    if (!Character.isLetterOrDigit(next) || cjk(next)) break;
                    i += Character.charCount(next);
                }
            }
            frequencies.merge(text.substring(begin, i), 1, Integer::sum);
        }
        return frequencies;
    }

    /** Packed posting lists avoid one object per document-term pair. */
    private static final class Posting {
        private int[] pairs = new int[4];
        private int used;

        void add(int doc, int tf) {
            if (used == pairs.length) pairs = Arrays.copyOf(pairs, used * 2);
            pairs[used++] = doc;
            pairs[used++] = tf;
        }

        void score(double[] scores, double[] lengthPenalty) {
            int df = used / 2;
            double idf = Math.log1p((scores.length - df + .5) / (df + .5));
            for (int j = 0; j < used; j += 2) {
                int doc = pairs[j], tf = pairs[j + 1];
                scores[doc] += idf * tf * (K1 + 1) / (tf + lengthPenalty[doc]);
            }
        }
    }
}
