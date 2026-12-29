package io.agentstudio.knowledge.service;

import static io.agentstudio.contracts.KnowledgeProtocol.MAX_VECTOR_LANES;
import static io.agentstudio.knowledge.service.KnowledgeProcessing.*;
import static io.agentstudio.knowledge.engine.KnowledgeEngine.rrf;
import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.knowledge.service.KnowledgeStore.Doc;
import io.agentstudio.knowledge.service.KnowledgeStore.Snapshot;
import io.agentstudio.knowledge.elastic.KnowledgeElastic.Match;
import io.agentstudio.knowledge.engine.KnowledgeEngine;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Hit;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** One query over one authorized snapshot. All search routes resolve into the same source entries. */
final class KnowledgeRetrieval {
    private final RetrievalSettings settings;
    private final KnowledgeProcessing processing;
    private final Snapshot snapshot;
    private final KnowledgeEngine engine;
    private final KnowledgeChunks chunks;
    private final LinkedHashSet<String> stages = new LinkedHashSet<>(), warnings = new LinkedHashSet<>();
    private final Map<Entry, Candidate> pool = new LinkedHashMap<>();
    private final JsonNode profile;
    private ObjectNode round;

    private void sample(String channel, Entry entry, double score, int rank) {
        var route = round.withObject("/" + channel);
        route.put("count", route.path("count").asInt() + 1);
        if (rank <= 5) {
            var doc = snapshot.doc(entry.documentId());
            var sample = route.withArray("samples").addObject().put("rank", rank).put("score", score);
            locate(sample, doc, entry);
        }
    }

    private static void locate(ObjectNode out, Doc doc, Entry entry) {
        out.put("documentId", doc.id()).put("name", entry.filename())
                .put("chunkId", doc.data().path("chunkSet").asText(doc.id()) + ":" + (entry.chunk().index()+1))
                .put("index", entry.chunk().index());
    }

    private void positions(String stage, List<Candidate> ranked) {
        var rows = processing.trace.putArray(stage);
        for (int i = 0; i < Math.min(20, ranked.size()); i++) {
            var item = ranked.get(i);
            var row = rows.addObject().put("rank", i+1).put("score", item.score)
                    .put("fusionRank", item.fusionRank);
            if (item.rerank != null) row.put("rerankScore", item.rerank);
            locate(row, snapshot.doc(item.entry.documentId()), item.entry);
        }
    }

    KnowledgeRetrieval(KnowledgeProcessing processing, Snapshot snapshot, KnowledgeEngine engine) {
        this.processing = processing;
        this.snapshot = snapshot;
        this.engine = engine;
        this.chunks = new KnowledgeChunks(snapshot, engine.entries());
        profile = snapshot.base().profile();
        settings = RetrievalSettings.read(profile);
    }

    private static final class Candidate {
        final Entry entry;
        int lexicalRank, characterRank, vectorRank, esRank;
        double bm25, bm25Relative, similarity, vector, lexical, elasticRelative, score, fused;
        boolean exact;
        Double rerank;
        int fusionRank;
        boolean weighted;
        int faqRank, entityRank;
        double faqScore, entityScore;

        void field(boolean faq, int rank, double score) {
            if (faq && better(rank, score, faqRank, faqScore)) {
                faqRank = rank;
                faqScore = score;
            } else if (!faq && better(rank, score, entityRank, entityScore)) {
                entityRank = rank;
                entityScore = score;
            }
        }

        void mix(double weight, int routes, double faqMax, double entityMax) {
            // Local and ES share a single vote, on the same scale used by their gates.
            double words = (Math.max(bm25Relative, elasticRelative) + (characterRank == 0 ? 0 : similarity)
                    + (faqMax > 0 ? faqScore / faqMax : 0) + (entityMax > 0 ? entityScore / entityMax : 0)) / routes;
            double semantic = vectorRank == 0 ? 0 : (vector + 1) / 2;
            score = fused = words * (1 - weight) + semantic * weight;
            weighted = true;
        }

        Candidate(Entry entry) {
            this.entry = entry;
        }

        private static boolean better(int rank, double value, int previousRank, double previousValue) {
            return rank > 0 && (previousRank == 0 || rank < previousRank
                    || rank == previousRank && value > previousValue);
        }

        // Variants can improve a rank, but cannot cast extra votes for the same source chunk.
        void local(Hit hit) {
            if (better(hit.lexicalRank(), hit.bm25Relative(), lexicalRank, bm25Relative)) {
                lexicalRank = hit.lexicalRank();
                bm25 = hit.bm25();
                bm25Relative = hit.bm25Relative();
            }
            if (better(hit.characterRank(), hit.similarity(), characterRank, similarity)) {
                characterRank = hit.characterRank();
                similarity = hit.similarity();
            }
            exact |= hit.exact();
        }

        void elastic(int rank, double value, double relative) {
            if (better(rank, relative, esRank, elasticRelative)) {
                elasticRelative = relative;
                esRank = rank;
                lexical = value;
            }
        }

        void semantic(int rank, double value) {
            if (better(rank, value, vectorRank, vector)) {
                vectorRank = rank;
                vector = value;
            }
        }

        void fuse(int k, double weight, int routes) {
            // Keep a single lexical vote when local and ES BM25 agree.
            int rank = lexicalRank;
            if (esRank > 0 && (rank == 0 || esRank < rank)) rank = esRank;
            double words = (rrf(rank, k) + rrf(characterRank, k) + rrf(faqRank, k) + rrf(entityRank, k)) / routes;
            score = fused = words * (1 - weight) + rrf(vectorRank, k) * weight;
        }

        ObjectNode json() {
            var out = JSON.createObjectNode().put("score", score).put("fusionScore", fused).put("fusionRank", fusionRank)
                    .put("bm25", bm25).put("bm25Relative", bm25Relative).put("lexicalRank", lexicalRank)
                    .put("similarity", similarity).put("characterRank", characterRank)
                    .put("exact", exact);
            if (!weighted) out.put("rrfScore", fused);
            if (vectorRank != 0) out.put("vectorRank", vectorRank).put("vectorScore", vector);
            if (esRank != 0) out.put("elasticRank", esRank).put("elasticScore", lexical).put("elasticRelative", elasticRelative);
            if (faqRank != 0) out.put("faqRank", faqRank).put("faqScore", faqScore);
            if (entityRank != 0) out.put("entityRank", entityRank).put("entityScore", entityScore);
            if (rerank != null) out.put("rerankScore", rerank);
            return out;
        }
    }

    ObjectNode search(String query, String picture, String mode, int limit) throws Exception {
        return search(query, picture, mode, limit, Map.of());
    }

    ObjectNode search(String query, String picture, String mode, int limit, Map<String, String> variants) throws Exception {
        long started = System.nanoTime();
        if (limit == 0) limit = settings.topK();
        if (limit < 1 || limit > 20) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        boolean hybrid = "hybrid".equals(mode);
        boolean lexical = "text".equals(mode) || hybrid && (!profile.path("enabled").asBoolean() || settings.semanticWeight() < 1);
        boolean semantic = "vector".equals(mode) || hybrid && settings.semanticWeight() > 0;
        boolean enabled = profile.path("enabled").asBoolean();
        var queries = new LinkedHashSet<String>();
        queries.add(query.strip());
        String rankQuery = query;
        if (picture.isEmpty()) {
            // Older profiles authorize at most two alternatives. Explicit strategies can
            // add one rewrite, three expansions and two independent subqueries.
            int capacity = profile.at("/enrichment/queryPolicy").isObject() ? 7 : 3;
            for (var variant : variants.entrySet()) {
                if (queries.size() == capacity) break;
                String term = variant.getKey();
                if (term == null || term.isBlank() || term.length() > 2048) continue;
                if (queries.add(term.strip()) && "query_rewrite".equals(variant.getValue())) rankQuery = term.strip();
            }
        }
        var original = KnowledgeEngine.filter(query);
        Map<String,float[]> vectorsByTerm = Map.of();
        if (enabled && semantic && picture.isEmpty() && queries.size() > 1
                && profile.at("/enrichment/queryPolicy").isObject()
                && snapshot.files().stream().anyMatch(doc -> !active(snapshot.base(), doc).isMissingNode())) {
            // One gateway batch for the original and its variants. The provider adapter may
            // split the batch for single-input models. A failed batch must not lose the query.
            try {
                var inputs = List.copyOf(queries);
                var encoded = processing.embed(inputs, "");
                var batch = new HashMap<String,float[]>();
                for (int i = 0; i < inputs.size(); i++)
                    batch.put(inputs.get(i), KnowledgeVectors.unit(encoded.get(i)));
                vectorsByTerm = batch;
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception unavailable) {
                // Use the ordinary per-query path, including its lexical fallback and diagnostics.
            }
        }
        for (String term : queries) {
            long begin = System.nanoTime();
            var route = processing.trace.withArray("rounds").addObject().put("term", term);
            round = route.putObject("channels");
            if (lexical) {
                round.putObject("bm25").put("count", 0);
                if (hybrid) round.putObject("character").put("count", 0);
                stages.add("bm25");
                if (hybrid) {
                    stages.add("character");
                    var allowed = original.and(KnowledgeEngine.filter(term));
                    for (boolean faq : new boolean[] {true, false}) {
                        var field = faq ? "faq" : "entity";
                        var items = engine.fieldHits(term, faq, settings.recallDepth(),
                                profile.path("retrieval").path(field + "Min").asDouble(0), allowed);
                        if (!items.isEmpty()) stages.add(field);
                        int rank = 0;
                        round.putObject(field).put("count", 0);
                        for (var item : items) {
                            pool.computeIfAbsent(item.entry(), Candidate::new).field(faq, ++rank, item.score());
                            sample(field, item.entry(), item.score(), rank);
                        }
                    }
                }
                for (Hit hit : engine.candidates(term, hybrid, settings.recallDepth(), settings.bm25Min(),
                        original)) {
                    pool.computeIfAbsent(hit.entry(), Candidate::new).local(hit);
                    if (hit.lexicalRank() > 0) sample("bm25", hit.entry(), hit.bm25Relative(), hit.lexicalRank());
                    if (hit.characterRank() > 0) sample("character", hit.entry(), hit.similarity(), hit.characterRank());
                }
            }
            if (enabled && (semantic || profile.path("elastic").asBoolean()))
                recall(term, picture, lexical, semantic, original.and(KnowledgeEngine.filter(term)), vectorsByTerm.get(term));
            else if (semantic) warnings.add("KNOWLEDGE_MODEL_UNAVAILABLE");
            route.put("ms", (System.nanoTime() - begin) / 1_000_000);
        }
        long recalled = System.nanoTime();
        // Model ranking and rank fusion are mutually exclusive, including for legacy profiles.
        boolean weighted = !hybrid || profile.path("rerank").asBoolean()
                || "weighted".equals(profile.at("/retrieval/fusion").asText());
        if (hybrid) stages.add(weighted ? "weighted" : "rrf");
        var ranked = new ArrayList<>(pool.values());
        var counts = JSON.createObjectNode().put("unique", ranked.size())
                .put("bm25", ranked.stream().filter(c -> c.lexicalRank > 0 || c.esRank > 0).count())
                .put("character", ranked.stream().filter(c -> c.characterRank > 0).count())
                .put("vector", ranked.stream().filter(c -> c.vectorRank > 0).count())
                .put("faq", ranked.stream().filter(c -> c.faqRank > 0).count())
                .put("entity", ranked.stream().filter(c -> c.entityRank > 0).count());
        boolean words = ranked.stream().anyMatch(c -> c.lexicalRank != 0 || c.esRank != 0);
        boolean characters = ranked.stream().anyMatch(c -> c.characterRank != 0);
        boolean vectors = ranked.stream().anyMatch(c -> c.vectorRank != 0);
        // Normalize only over routes with eligible matches. Explicitly zero-weight routes never ran.
        double faqMax = ranked.stream().mapToDouble(c -> c.faqScore).max().orElse(0);
        double entityMax = ranked.stream().mapToDouble(c -> c.entityScore).max().orElse(0);
        int routes = (words ? 1 : 0) + (characters ? 1 : 0) + (faqMax > 0 ? 1 : 0) + (entityMax > 0 ? 1 : 0);
        double weight = !vectors ? 0 : routes == 0 ? 1 : settings.semanticWeight();
        routes = Math.max(1, routes);
        if (weighted) {
            for (var hit : ranked) hit.mix(weight, routes, faqMax, entityMax);
        } else {
            for (var hit : ranked) hit.fuse(settings.rrfK(), weight, routes);
        }
        if (hybrid) {
            double minimum = profile.at("/retrieval/fusionMin").asDouble(0);
            ranked.removeIf(item -> item.fused < minimum);
        }
        ranked.sort(Comparator.comparingDouble((Candidate h) -> h.score).reversed()
                .thenComparing(h -> h.entry.documentId()).thenComparingInt(h -> h.entry.chunk().index()));
        for (int i = 0; i < ranked.size(); i++) ranked.get(i).fusionRank = i + 1;
        counts.put("fused", ranked.size());
        processing.trace.put("effectiveSemanticWeight", weight);
        positions("fused", ranked);
        long fused = System.nanoTime();
        // An explicit disable must never invoke a model. Do not let a missing model
        // turn a required score threshold into an unfiltered result.
        // Older libraries only ranked hybrid searches. For an explicit retrieval
        // profile the configured ranker is also usable on a single recall channel.
        boolean reranking = picture.isEmpty() && (settings.rerankMin() > 0
                || (hybrid || profile.has("retrieval")) && profile.path("enabled").asBoolean(true)
                        && profile.path("rerank").asBoolean());
        if (reranking && !ranked.isEmpty()) rerank(rankQuery, ranked, limit);
        counts.put("ranked", ranked.size());
        if (reranking && stages.contains("rerank")) positions("reranked", ranked);
        long reranked = System.nanoTime();
        boolean confirm = enabled && picture.isEmpty() && profile.at("/enrichment/semanticConfirm").asBoolean()
                && !ranked.isEmpty();
        if (confirm) {
            int window = Math.min(ranked.size(), Math.min(20, 2 * limit));
            var selected = ranked.subList(0, window).stream().map(h -> h.entry).toList();
            try {
                var kept = KnowledgeEnrichment.confirm(processing.callback, query, selected);
                for (int i = ranked.size() - 1; i >= 0; i--)
                    if (!kept.contains(i)) ranked.remove(i);
                stages.add("semantic_confirm");
                positions("confirmed", ranked);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception unavailable) {
                warnings.add("KNOWLEDGE_CONFIRM_FAILED");
                ranked.clear();
            }
        }

        var out = JSON.createObjectNode().put("mode", mode);
        out.putObject("timings")
                .put("recall", TimeUnit.NANOSECONDS.toMillis(recalled - started))
                .put("fusion", TimeUnit.NANOSECONDS.toMillis(fused - recalled))
                .put("rerank", TimeUnit.NANOSECONDS.toMillis(reranked - fused));
        if (confirm) out.withObject("/timings").put("semantic_confirm",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reranked));
        var results = out.putArray("hits");
        for (var hit : ranked) {
            if (results.size() >= limit) break;
            var doc = snapshot.doc(hit.entry.documentId());
            var node = hit.json().put("baseId", snapshot.base().id()).put("documentId", doc.id())
                    .put("revision", doc.revision()).put("name", hit.entry.filename());
            if (doc.data().has("mimeType")) node.set("mimeType", doc.data().get("mimeType"));
            var chunk = chunks.view(doc, hit.entry);
            if (hit.entry.chunk().table() && hit.entry.chunk().text().length() > 5000) {
                String table = hit.entry.chunk().text();
                String window = TableWindows.bestWindow(table, query);
                chunk.put("matchStart", table.indexOf(window)).put("matchLength", window.length());
            }
            if (chunk.has("parentText")) stages.add("parent");
            node.set("chunk", chunk);
            results.add(node);
        }
        counts.put("confirmed", ranked.size()).put("returned", results.size());
        out.set("counts", counts);
        // Capture the policy that produced this round, including thresholds on zero-hit routes.
        var thresholds = out.putObject("thresholds");
        if (lexical) {
            thresholds.put("bm25Min", settings.bm25Min());
            if (hybrid) {
                thresholds.put("faqMin", profile.at("/retrieval/faqMin").asDouble(0));
                thresholds.put("entityMin", profile.at("/retrieval/entityMin").asDouble(0));
            }
        }
        if (enabled && semantic) thresholds.put("vectorMin", settings.vectorMin());
        if (hybrid) thresholds.put("fusionMin", profile.at("/retrieval/fusionMin").asDouble(0));
        if (reranking)
            thresholds.put("rerankMin", settings.rerankMin());
        out.set("stages", JSON.valueToTree(stages));
        out.set("warnings", JSON.valueToTree(warnings));
        return out;
    }

    private float[] embed(String query, String picture) throws Exception {
        if (!picture.isEmpty() && !profile.path("multimodal").asBoolean()) {
            warnings.add("KNOWLEDGE_MULTIMODAL_REQUIRED");
            return null;
        }
        if (!picture.isEmpty() && profile.has("vision")) {
            query = KnowledgePictures.caption(processing.describe(picture));
            picture = "";
            stages.add("vision");
            processing.trace.put("imageQuery", query);
        }
        var result = processing.embed(List.of(query), picture);
        if (result.size() != 1) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        return KnowledgeVectors.unit(result.get(0));
    }

    private void recall(String query, String picture, boolean lexical, boolean semantic,
            Predicate<Entry> filter, float[] prepared) throws Exception {
        var base = snapshot.base();
        Map<String,Doc> remote = new LinkedHashMap<>(), local = new LinkedHashMap<>();
        for (var doc : snapshot.files()) {
            var state = active(base, doc);
            if (state.isMissingNode()) {
                warnings.add(switch (doc.data().path("indexStatus").asText()) {
                    case "failed" -> "KNOWLEDGE_RECALL_FAILED_DOCUMENT";
                    case "processing", "pending" -> "KNOWLEDGE_RECALL_PROCESSING_DOCUMENT";
                    case "paused" -> "KNOWLEDGE_RECALL_PAUSED_DOCUMENT";
                    case "unconfigured" -> "KNOWLEDGE_RECALL_UNCONFIGURED_DOCUMENT";
                    default -> "KNOWLEDGE_REINDEX_REQUIRED";
                });
                continue;
            }
            boolean useES = profile.path("elastic").asBoolean();
            boolean inES = useES && state.path("elastic").asBoolean();
            if (useES && !inES) warnings.add("KNOWLEDGE_ES_UNAVAILABLE");
            (inES ? remote : local).put(state.path("generation").asText(), doc);
        }
        if (remote.isEmpty() && (!semantic || local.isEmpty())) return;
        float[] vector = null;
        try {
            if (semantic) vector = prepared != null ? prepared : embed(query, picture);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception unavailable) {
            warnings.add("KNOWLEDGE_MODEL_UNAVAILABLE");
        }
        if (vector == null && !lexical) return;
        Map<Entry, Double> scores = new HashMap<>();
        if (!remote.isEmpty()) {
            var first = active(base, remote.values().iterator().next());
            int dims = first.path("dimensions").asInt();
            try {
                if (vector != null && dims != vector.length || remote.values().stream()
                        .anyMatch(d -> active(base, d).path("dimensions").asInt() != dims)) {
                    warnings.add("KNOWLEDGE_REINDEX_REQUIRED");
                    throw fail(409, "KNOWLEDGE_MODEL_CHANGED");
                }
                int lanes = remote.values().stream().mapToInt(doc -> active(base, doc).path("lanes").asInt(1))
                        .max().orElse(1);
                int window = settings.recallDepth() * Math.min(MAX_VECTOR_LANES, Math.max(1, lanes));
                var result = processing.elastic.search(scope(base.tenant(), base.id(), first),
                        List.copyOf(remote.keySet()), lexical ? query : "", vector, window);
                if (lexical) {
                    stages.add("es_bm25");
                    round.putObject("es_bm25").put("count", 0);
                    Map<Entry, Double> keywords = new LinkedHashMap<>();
                    for (Match match : result.lexical()) {
                        if (!Double.isFinite(match.score()) || match.score() < 0) continue;
                        var entry = resolve(remote, match, filter);
                        if (entry != null) keywords.merge(entry, match.score(), Math::max);
                    }
                    var best = keywords.entrySet().stream().sorted(Map.Entry.<Entry, Double>comparingByValue()
                            .reversed()).limit(settings.recallDepth()).toList();
                    double peak = best.isEmpty() ? 0 : best.get(0).getValue();
                    for (int i = 0; i < best.size(); i++) {
                        var item = best.get(i);
                        double relative = peak > 0 ? item.getValue() / peak : 0;
                        if (relative < settings.bm25Min()) break;
                        sample("es_bm25", item.getKey(), relative, i+1);
                        pool.computeIfAbsent(item.getKey(), Candidate::new).elastic(i + 1, item.getValue(), relative);
                    }
                }
                if (vector != null) {
                    stages.add("es_vector");
                    round.putObject("vector").put("count", 0).put("elastic", true);
                    for (Match match : result.vectors()) {
                        if (match.score() < settings.vectorMin() || match.score() > 1) continue;
                        var entry = resolve(remote, match, filter);
                        if (entry != null) scores.merge(entry, match.score(), Math::max);
                    }
                }
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception unavailable) {
                warnings.add("KNOWLEDGE_ES_UNAVAILABLE");
                local.putAll(remote);
            }
        }
        if (vector == null) return;
        for (var doc : local.values()) {
            var state = active(base, doc);
            if (state.path("dimensions").asInt() != vector.length) {
                warnings.add("KNOWLEDGE_REINDEX_REQUIRED");
                continue;
            }
            float[][] values;
            try {
                values = processing.vectors.read(processing, doc, state);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception unavailable) {
                warnings.add(unavailable instanceof io.agentstudio.knowledge.KnowledgeSupport.Failure
                        && "KNOWLEDGE_INDEX_LIMIT".equals(unavailable.getMessage())
                        ? "KNOWLEDGE_INDEX_LIMIT" : "KNOWLEDGE_REINDEX_REQUIRED");
                continue;
            }
            stages.add("vector");
            round.withObject("/vector").put("local", true);
            int count = doc.data().path("chunkCount").asInt();
            int lanes = state.path("lanes").asInt(1);
            if (count < 1 || count > 2048 || lanes < 1 || lanes > MAX_VECTOR_LANES || values.length != lanes * count) {
                warnings.add("KNOWLEDGE_REINDEX_REQUIRED");
                continue;
            }
            for (int i = 0; i < values.length; i++) {
                var entry = chunks.find(doc, i % count);
                if (entry == null || !filter.test(entry)) continue;
                double cosine = 0;
                for (int j = 0; j < vector.length; j++) cosine += (double) values[i][j] * vector[j];
                if (Double.isFinite(cosine))
                    scores.merge(entry, Math.max(-1, Math.min(1, cosine)), Math::max);
            }
        }
        var order = scores.entrySet().stream()
                .filter(e -> e.getValue() >= settings.vectorMin() && e.getValue() <= 1)
                .sorted(Map.Entry.<Entry,Double>comparingByValue()
                .reversed().thenComparing(e -> e.getKey().documentId())
                .thenComparingInt(e -> e.getKey().chunk().index())).limit(settings.recallDepth()).toList();
        for (int i = 0; i < order.size(); i++) {
            var entry = order.get(i);
            sample("vector", entry.getKey(), entry.getValue(), i+1);
            pool.computeIfAbsent(entry.getKey(), Candidate::new).semantic(i + 1, entry.getValue());
        }
    }

    private Entry resolve(Map<String,Doc> allowed, Match match, Predicate<Entry> filter) {
        Doc doc = allowed.get(match.generation());
        if (doc == null || !Double.isFinite(match.score()) || match.chunkIndex() < 0) return null;
        int lanes = active(snapshot.base(), doc).path("lanes").asInt(1);
        if (lanes < 1 || lanes > MAX_VECTOR_LANES || match.chunkIndex() / 2048 >= lanes) return null;
        Entry entry = chunks.find(doc, match.chunkIndex() % 2048);
        return entry != null && filter.test(entry) ? entry : null;
    }

    private void rerank(String query, List<Candidate> ranked, int limit) throws Exception {
        boolean required = settings.rerankMin() > 0;
        if (!profile.path("enabled").asBoolean(true) || !profile.path("rerank").asBoolean()) {
            if (required) rejectUnscored(ranked);
            return;
        }
        int window = Math.min(ranked.size(), Math.max(limit, settings.rerankDepth()));
        var top = ranked.subList(0, window);
        // Raw image slots can retain their fused order only when no minimum rerank score is required.
        var text = new ArrayList<Candidate>();
        var positions = new ArrayList<Integer>();
        for (int i = 0; i < top.size(); i++) {
            var item = top.get(i);
            var doc = snapshot.doc(item.entry.documentId());
            if (doc.image() && !active(snapshot.base(), doc).path("caption").asBoolean()) {
                if (required) warnings.add("KNOWLEDGE_RERANK_UNAVAILABLE");
                continue;
            }
            text.add(item);
            positions.add(i);
        }
        if (text.isEmpty()) {
            if (required) rejectUnscored(ranked);
            return;
        }
        try {
            processing.trace.put("rerankInputs", text.size()).put("rerankQuery", query);
            var scores = processing.rerank(query,
                    text.stream().map(h -> KnowledgeChunks.rankingText(h.entry, query)).toList());
            if (scores.length != text.size() || Arrays.stream(scores).anyMatch(s -> !Double.isFinite(s)))
                throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
            boolean logits = Arrays.stream(scores).anyMatch(s -> s < 0 || s > 1);
            for (int i = 0; i < text.size(); i++) {
                var item = text.get(i);
                item.score = logits ? 1 / (1 + Math.exp(-scores[i])) : scores[i];
                item.rerank = item.score;
            }
            text.sort(Comparator.comparingDouble((Candidate h) -> h.rerank).reversed());
            for (int i = 0; i < positions.size(); i++) top.set(positions.get(i), text.get(i));
            // Never backfill filtered results from outside the scored window.
            ranked.subList(window, ranked.size()).clear();
            if (required) ranked.removeIf(c -> c.rerank == null || c.rerank < settings.rerankMin());
            stages.add("rerank");
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception unavailable) {
            rejectUnscored(ranked);
        }
    }

    private void rejectUnscored(List<Candidate> ranked) {
        warnings.add("KNOWLEDGE_RERANK_UNAVAILABLE");
        if (settings.rerankMin() > 0) ranked.clear();
    }
}
