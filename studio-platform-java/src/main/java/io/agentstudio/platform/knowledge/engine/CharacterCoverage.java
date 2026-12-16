package io.agentstudio.platform.knowledge.engine;

import java.util.Arrays;

/**
 * Coverage of distinct query characters and adjacent pairs in overlapping text windows. Measuring
 * coverage relative to the query keeps a relevant sentence in a long paragraph competitive. The
 * scratch arrays are owned by one search and never shared between threads.
 */
final class CharacterCoverage {
    private final long[] keys;
    private final int[] seen;
    private final int singles;
    private final int pairs;
    private final int width;
    // Only allocate Unicode blocks that appear in the query. Skipping a nonmatching character
    // then needs two array lookups, even for a long question.
    private final int[][] symbols = new int[(Character.MAX_CODE_POINT >>> 8) + 1][];
    private int generation;

    CharacterCoverage(int[] query) {
        width = Math.max(32, query.length * 3);
        long[] grams = new long[Math.max(0, query.length * 2 - 1)];
        for (int i = 0; i < query.length; i++) {
            grams[i] = query[i];
            if (i > 0) grams[query.length + i - 1] = pair(query[i - 1], query[i]);
        }
        keys = Arrays.stream(grams).distinct().sorted().toArray();
        singles = (int) Arrays.stream(keys).filter(k -> k <= Character.MAX_CODE_POINT).count();
        pairs = keys.length - singles;
        seen = new int[keys.length];
        for (int i = 0; i < singles; i++) {
            int cp = (int) keys[i];
            int block = cp >>> 8;
            if (symbols[block] == null) symbols[block] = new int[256];
            symbols[block][cp & 255] = i + 1;
        }
    }

    private static long pair(int a, int b) {
        return ((long) a << 21) | b;
    }

    private boolean firstInWindow(long key) {
        int at = Arrays.binarySearch(keys, singles, keys.length, key);
        if (at < 0 || seen[at] == generation) return false;
        seen[at] = generation;
        return true;
    }

    double score(int[] text) {
        // Single-character queries are handled by literal matching alone.
        if (pairs == 0) return 0;
        double best = 0;
        for (int start = 0; start < text.length; start += width / 2) {
            generation++;
            int end = Math.min(text.length, start + width);
            int singleHits = 0, pairHits = 0;
            boolean priorMatched = false;
            for (int i = start; i < end; i++) {
                int cp = text[i];
                int[] block = symbols[cp >>> 8];
                int pos = block == null ? -1 : block[cp & 255] - 1;
                if (pos >= 0) {
                    if (seen[pos] != generation) {
                        seen[pos] = generation;
                        singleHits++;
                    }
                    if (priorMatched && firstInWindow(pair(text[i - 1], cp))) pairHits++;
                }
                priorMatched = pos >= 0;
            }
            // Short queries need a real pair. Reordered longer terms may have no pairs in common.
            if (pairHits > 0 || (singles >= 3 && singleHits * 4 >= singles * 3)) {
                best =
                        Math.max(
                                best,
                                .4 * ((double) singleHits / singles)
                                        + .6 * ((double) pairHits / pairs));
                if (best >= 1) return 1;
            }
            if (end == text.length) break;
        }
        return best >= .3 ? best : 0;
    }
}
