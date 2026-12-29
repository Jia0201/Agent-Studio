package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.KnowledgeProtocol.Callback;
import io.agentstudio.knowledge.elastic.KnowledgeElastic;
import io.agentstudio.knowledge.elastic.KnowledgeElastic.Scope;
import io.agentstudio.knowledge.engine.KnowledgeEngine;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Chunk;
import io.agentstudio.knowledge.engine.KnowledgeEngine.Entry;
import io.agentstudio.knowledge.service.KnowledgeStore.Snapshot;

import java.util.*;
import java.util.concurrent.*;

/** Knowledge data plane. No access to platform SQL, user sessions or model credentials. */
public final class KnowledgeOperations implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KnowledgeOperations.class);
    private final KnowledgeElastic elastic;
    private final PlatformCallbacks callbacks;
    private final Executor workers;
    private final String instance = java.util.UUID.randomUUID().toString();
    private volatile boolean stopping;
    private final KnowledgeIndexes indexes = new KnowledgeIndexes();
    private final KnowledgeVectors vectors = new KnowledgeVectors();
    private final Semaphore searches = new Semaphore(4);

    public KnowledgeOperations(Map<String, String> config, KnowledgeElastic elastic) {
        this.elastic = Objects.requireNonNull(elastic);
        callbacks = new PlatformCallbacks(config);
        int threads = Integer.parseInt(config.get("STUDIO_KNOWLEDGE_WORKERS"));
        int queue = Integer.parseInt(config.get("STUDIO_KNOWLEDGE_QUEUE"));
        workers = new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queue), new ThreadPoolExecutor.AbortPolicy());
    }

    /** In-memory contract transport for integration tests. */
    public KnowledgeOperations(KnowledgeElastic elastic, Executor workers) {
        this.elastic = elastic;
        this.workers = workers;
        callbacks = null;
    }

    @Override public void close() {
        stopping = true;
        if (workers instanceof ExecutorService service) {
            // Waiting builds remain durable at the platform. Don't start another file during shutdown.
            service.shutdownNow();
            try {
                service.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                service.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        if (callbacks != null) {
            callbacks.close();
        }
    }

    public JsonNode handle(String action, String tenant, String space, String user, JsonNode body)
            throws Exception {
        if (action.equals("recalls") || action.equals("record"))
            return elastic.journal(tenant, space, action.equals("record"), body);
        Callback callback = null;
        if (Set.of("build", "document", "search", "preview").contains(action)) {
            try {
                callback = callbacks.grant(tenant, space, user, body.path("ticket").asText());
            } catch (IllegalArgumentException invalid) {
                throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
            }
        }
        return run(action, tenant, body, callback);
    }

    public JsonNode run(String action, String tenant, JsonNode input, Callback callback) throws Exception {
        var processing = new KnowledgeProcessing(callback, elastic, vectors);
        try {
            return switch (action) {
                case "settings" -> JSON.createObjectNode().put("elasticConfigured", elastic.configured()).put("workerId", instance);
                case "parse" -> parse(input);
                case "preview" -> preview(input, processing);
                case "build" -> {
                    workers.execute(() -> processing.build(tenant, instance, () -> stopping));
                    yield JSON.createObjectNode().put("accepted", true).put("workerId", instance);
                }
                case "remove" -> {
                    remove(tenant, input);
                    yield JSON.createObjectNode().put("accepted", true);
                }
                case "search", "document" -> {
                    var snapshot = JSON.treeToValue(input.path("snapshot"), Snapshot.class);
                    if (!tenant.equals(snapshot.base().tenant())) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                    if (action.equals("document")) yield document(snapshot, processing);
                    if (!searches.tryAcquire()) throw fail(429, "KNOWLEDGE_INDEX_BUSY");
                    try {
                        var query = input.path("query").asText();
                        var image = input.path("imageDataUrl").asText();
                        if (!image.isEmpty()) image = KnowledgePictures.query(image);
                        String mode = input.path("mode").asText();
                        int limit = input.path("limit").asInt();
                        if (limit < 1 || limit > 20 || !Set.of("text", "hybrid", "vector").contains(mode)
                                || query.length() > 2048 || (image.isEmpty() == query.isBlank())
                                || !image.isEmpty() && !"vector".equals(mode))
                            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
                        var response = search(snapshot, processing, query,
                                input.path("previousQuestion").asText(""), image, mode, limit);
                        if (input.path("capture").asBoolean()) response.set("_trace", processing.trace);
                        yield response;
                    } finally {
                        searches.release();
                    }
                }
                default -> throw fail(404, "KNOWLEDGE_ROUTE_NOT_FOUND");
            };
        } catch (RejectedExecutionException busy) {
            throw fail(429, "KNOWLEDGE_INDEX_BUSY");
        }
    }

    private ObjectNode search(Snapshot snapshot, KnowledgeProcessing processing, String query, String previous, String image,
            String mode, int limit) throws Exception {
        var profile = snapshot.base().profile();
        var settings = profile.path("enrichment");
        long start = System.nanoTime();
        if (previous.length() > 1024) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        var policy = settings.path("queryPolicy");
        boolean legacy = !policy.isObject();
        if (!image.isEmpty() || !legacy && !(settings.path("queryRewrite").asBoolean()
                && Set.of("auto", "context").contains(policy.path("rewrite").asText()))) previous = "";
        // Load the authorized entries exactly once, before deriving legacy query background.
        var engine = indexes.index(snapshot, processing);
        long indexed = System.nanoTime();
        var variants = new LinkedHashMap<String, String>();
        var seen = new HashSet<String>();
        seen.add(KnowledgeEnrichment.queryKey(query));
        boolean failed = false;
        if (profile.path("enabled").asBoolean() && profile.has("generation") && image.isEmpty()) {
            boolean rewrite = settings.path("queryRewrite").asBoolean();
            boolean expand = settings.path("queryExpand").asBoolean();
            boolean useSummary = rewrite || expand;
            var context = KnowledgeQueryContext.of(useSummary ? profile.path("librarySummary").asText("") : "",
                    useSummary ? engine.entries() : List.of());
            var rules = legacy ? JSON.createObjectNode().put("rewrite", "auto").put("expand", "auto") : policy;
            KnowledgeEnrichment.QueryPair pair = null;
            int budget = legacy ? 2 : 6;
            for (String flag : List.of("queryRewrite", "queryExpand", "queryDecompose")) {
                if (!settings.path(flag).asBoolean() || variants.size() >= budget) continue;
                String origin = switch (flag) {
                    case "queryRewrite" -> "query_rewrite";
                    case "queryExpand" -> "query_expand";
                    default -> "query_decompose";
                };
                var step = processing.trace.withArray("preparation").addObject().put("stage", origin);
                var generated = step.putArray("output");
                long stepStart = System.nanoTime();
                boolean shared = rewrite && expand && !flag.equals("queryDecompose");
                boolean first = flag.equals("queryRewrite");
                try {
                    List<String> terms;
                    if (shared) {
                        step.put("sharedCall", true);
                        // The expansion step consumes the same reply, even on failure. Never retry serially.
                        if (first) pair = KnowledgeEnrichment.rewriteAndExpand(processing.callback, query, rules, context, previous);
                        if (pair == null || (first ? pair.rewriteFailed() : pair.expandFailed())) {
                            failed = true;
                            step.put("failed", true);
                            continue;
                        }
                        terms = first ? pair.rewrite() : pair.expansions();
                    } else {
                        var selected = JSON.createObjectNode().put(flag, true);
                        selected.set("queryPolicy", rules);
                        terms = KnowledgeEnrichment.queries(processing.callback, query, selected, context, first ? previous : "");
                    }
                    for (String term : terms) {
                        if (variants.size() >= budget) break;
                        if (!seen.add(KnowledgeEnrichment.queryKey(term))) continue;
                        generated.add(term);
                        variants.put(term, origin);
                    }
                } catch (InterruptedException interrupted) {
                    throw interrupted;
                } catch (Exception unavailable) {
                    failed = true;
                    step.put("failed", true);
                } finally {
                    step.put("ms", shared && !first ? 0L : (System.nanoTime() - stepStart) / 1_000_000);
                }
            }
        }
        // An automatic rewrite may deliberately find that this is an unrelated new question.
        if (!previous.isBlank() && !"auto".equals(policy.path("rewrite").asText())
                && variants.isEmpty() && previous.length() + 1 + query.length() <= 512)
            variants.put(previous + " " + query, "context");
        long prepared = System.nanoTime();
        var result = new KnowledgeRetrieval(processing, snapshot, engine).search(query, image, mode, limit, variants);
        var routes = result.path("stages");
        var stages = result.putArray("stages");
        if (!previous.isBlank()) stages.add("context");
        if (!variants.isEmpty()) {
            result.set("queryVariants", JSON.valueToTree(variants.keySet()));
            result.set("queryOrigins", JSON.valueToTree(variants.values()));
            for (String origin : new LinkedHashSet<>(variants.values()))
                if (!"context".equals(origin)) stages.add(origin);
        }
        if (failed) result.withArray("warnings").add("KNOWLEDGE_QUERY_EXPANSION_FAILED");
        if (engine.entries().stream().anyMatch(e -> e.enrichment() != null)) stages.add("enrichment");
        for (var stage : routes) stages.add(stage);
        result.withObject("/timings").put("query", (prepared - indexed) / 1_000_000)
                .put("index", (indexed - start) / 1_000_000)
                .put("search", (System.nanoTime() - prepared) / 1_000_000);
        return result;
    }

    private static ObjectNode parse(JsonNode input) throws Exception {
        String name = input.path("name").asText();
        byte[] bytes = input.has("chunks") ? new byte[0] : input.path("content").binaryValue();
        if (bytes == null || name.isBlank() || name.length() > 150) throw fail(400, "KNOWLEDGE_FILE_INVALID");
        if (bytes.length > KnowledgeEngine.MAX_FILE_BYTES) throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
        String mime = KnowledgePictures.mime(name);
        List<Chunk> chunks;
        var parents = input.path("parentChild").asBoolean() ? new ArrayList<Integer>() : null;
        try {
            if (input.has("chunks")) {
                if (!mime.isEmpty() || !input.path("chunks").isArray()) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
                chunks = List.of(JSON.treeToValue(input.get("chunks"), Chunk[].class));
            } else if (mime.isEmpty()) chunks = KnowledgeEngine.parse(name, bytes, input.path("chunking"), parents);
            else {
                String dimensions = KnowledgePictures.prepare(bytes, mime, false);
                chunks = List.of(new Chunk(0, 0, 1, 1, name, name + " " + dimensions));
            }
        } catch (IllegalArgumentException e) {
            String code = e.getMessage();
            if (code == null || !code.matches("KNOWLEDGE_[A-Z_]+")) code = "KNOWLEDGE_FILE_INVALID";
            throw fail(code.endsWith("TOO_LARGE") || code.equals("KNOWLEDGE_INDEX_LIMIT") ? 413 : 422, code);
        }
        var engine = KnowledgeIndexes.build(chunks.stream().map(c -> new Entry("new", name, c)).toList());
        var result = JSON.createObjectNode().put("mimeType", mime).put("terms", engine.termCount())
                .put("postings", engine.postingCount()).put("normalizedLength", engine.normalizedLength());
        if (parents != null && !parents.isEmpty()) result.set("parentStarts", JSON.valueToTree(parents));
        result.set("chunks", JSON.valueToTree(chunks));
        return result;
    }

    private static ObjectNode preview(JsonNode input, KnowledgeProcessing processing) throws Exception {
        var parsed = parse(input);
        String name = input.path("name").asText();
        ObjectNode config = input.path("chunking").deepCopy();
        if (parsed.has("parentStarts")) config.set("parentStarts", parsed.get("parentStarts"));
        var pieces = JSON.treeToValue(parsed.path("chunks"), Chunk[].class);
        List<Entry> entries = Arrays.stream(pieces).map(chunk -> new Entry("new", name, chunk)).toList();
        boolean image = !parsed.path("mimeType").asText().isBlank();
        if (!image) entries = KnowledgeSegmentation.merge(entries, config, processing, input.path("batchSize").asInt(10));
        var output = JSON.createObjectNode().put("chunkCount", entries.size())
                .put("chunkMode", config.path("mode").asText("auto"));
        var sample = output.putArray("chunks");
        var data = JSON.createObjectNode().put("parentChild", !image && input.path("parentChild").asBoolean());
        data.set("chunking", config);
        var doc = new KnowledgeStore.Doc("new", "0", "0", data, JSON.createObjectNode());
        var base = new KnowledgeStore.Base("new", "preview", JSON.createObjectNode());
        var layout = new KnowledgeChunks(new Snapshot(base, List.of(doc)), entries);
        for (var entry : entries.subList(0, Math.min(entries.size(), 8))) sample.add(layout.view(doc, entry));
        return output;
    }

    private static ObjectNode document(Snapshot snapshot, KnowledgeProcessing processing) throws Exception {
        if (snapshot.files().size() != 1) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        var doc = snapshot.files().get(0);
        var entries = processing.entries(doc);
        var spans = new KnowledgeChunks(snapshot, entries);
        var out = JSON.createObjectNode();
        var chunks = out.putArray("chunks");
        for (var entry : entries) chunks.add(spans.view(doc, entry));
        return out;
    }

    private void remove(String tenant, JsonNode input) {
        String base = input.path("base").textValue();
        var generations = input.path("generations");
        if (base == null || !base.matches("[a-zA-Z0-9_-]{1,128}")
                || input.has("deleteBase") && !input.path("deleteBase").isBoolean()
                || input.has("generations") && !generations.isArray())
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        if (input.path("deleteBase").asBoolean()) {
            if (!generations.isEmpty()) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            if (elastic.configured()) workers.execute(() -> {
                try {
                    elastic.removeBase(tenant, base);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (Exception unavailable) {
                    LOG.warn("Knowledge base projection cleanup failed");
                }
            });
            return;
        }
        if (!generations.isArray() || generations.isEmpty()) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        var groups = new HashMap<Scope, LinkedHashSet<String>>();
        for (var state : generations) {
            var scope = KnowledgeProcessing.scope(tenant, base, state);
            groups.computeIfAbsent(scope, ignored -> new LinkedHashSet<>()).add(state.path("generation").asText());
        }
        if (elastic.configured()) workers.execute(() -> cleanup(groups));
    }

    private void cleanup(Map<Scope, LinkedHashSet<String>> groups) {
        for (var batch : groups.entrySet()) {
            var all = List.copyOf(batch.getValue());
            for (int from = 0; from < all.size(); from += 256) {
                var slice = all.subList(from, Math.min(all.size(), from + 256));
                try {
                    elastic.removeAll(batch.getKey(), slice);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception unavailable) {
                    LOG.warn("Retired knowledge projection cleanup failed");
                }
            }
        }
    }
}
