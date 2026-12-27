package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import io.agentstudio.knowledge.engine.KnowledgeEngine;

import java.util.*;
import java.util.concurrent.Semaphore;

/** One bounded, disposable per-process cache. The database, not this cache, owns membership. */
final class KnowledgeIndexes {
    private record Index(List<String> versions, KnowledgeEngine engine) {}

    private final LinkedHashMap<String, Index> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Semaphore builds = new Semaphore(2);

    static KnowledgeEngine build(List<KnowledgeEngine.Entry> entries) {
        try {
            return new KnowledgeEngine(entries);
        } catch (IllegalArgumentException bad) {
            if ("KNOWLEDGE_INDEX_LIMIT".equals(bad.getMessage()))
                throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
            throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        }
    }

    KnowledgeEngine index(KnowledgeStore.Snapshot snapshot, KnowledgeProcessing files) throws Exception {
        String id = snapshot.base().tenant() + ":" + snapshot.base().id();
        var versions = snapshot.files().stream().map(d -> d.version() + ":"
                + KnowledgeProcessing.active(snapshot.base(), d).path("generation").asText()).toList();
        synchronized (this) {
            var current = cache.get(id);
            if (current != null && current.versions().equals(versions)) return current.engine();
        }
        if (!builds.tryAcquire()) throw fail(429, "KNOWLEDGE_INDEX_BUSY");
        try {
            var entries = new ArrayList<KnowledgeEngine.Entry>();
            for (var doc : snapshot.files()) entries.addAll(files.entries(doc));
            var engine = build(entries);
            synchronized (this) {
                cache.put(id, new Index(versions, engine));
                while (overBudget()) cache.remove(cache.keySet().iterator().next());
            }
            return engine;
        } finally {
            builds.release();
        }
    }

    private boolean overBudget() {
        long terms = 0, postings = 0, chars = 0, entries = 0;
        for (var value : cache.values()) {
            var engine = value.engine();
            terms += engine.termCount();
            postings += engine.postingCount();
            chars += engine.normalizedLength();
            entries += engine.entries().size();
        }
        return cache.size() > 24
                || terms > KnowledgeEngine.MAX_TERMS
                || postings > KnowledgeEngine.MAX_POSTINGS
                || chars > KnowledgeEngine.MAX_NORMALIZED_LENGTH
                || entries > KnowledgeEngine.MAX_ENTRIES;
    }
}
