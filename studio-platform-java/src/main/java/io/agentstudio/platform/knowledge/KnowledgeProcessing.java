package io.agentstudio.platform.knowledge;

import static io.agentstudio.contracts.KnowledgeProtocol.MAX_VECTOR_LANES;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.models.KnowledgeUsage;
import static io.agentstudio.platform.knowledge.KnowledgeArtifacts.location;
import io.agentstudio.platform.knowledge.KnowledgeModels.Input;
import io.agentstudio.platform.knowledge.KnowledgeModels.Ref;
import io.agentstudio.platform.knowledge.KnowledgeStore.Base;
import io.agentstudio.platform.knowledge.KnowledgeStore.Doc;
import io.agentstudio.contracts.KnowledgeProtocol;
import io.agentstudio.platform.knowledge.KnowledgeStore.Snapshot;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import java.sql.Connection;
import java.util.*;

/** Pinned configuration and durable, compare-and-swap publication of derived indexes. */
final class KnowledgeProcessing {
    static final long STALE_MS = 30L * 60 * 1000;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KnowledgeProcessing.class);
    private final KnowledgeStore store;
    private final KnowledgeFiles files;
    private final KnowledgeModels models;
    private final KnowledgeSummaries summaries;
    final KnowledgeArtifacts artifacts;
    private final KnowledgeProtocol.Client<WorkspacePrincipal> client;

    KnowledgeProcessing(KnowledgeStore store, KnowledgeFiles files, KnowledgeModels models,
            KnowledgeProtocol.Client<WorkspacePrincipal> client) {
        this.store = store;
        this.files = files;
        this.artifacts = new KnowledgeArtifacts(files);
        this.models = models;
        this.summaries = new KnowledgeSummaries(store.resources, artifacts);
        this.client = client;
    }

    private boolean elastic(Actor actor) throws Exception {
        return client.invoke("settings", actor.principal(), JSON.createObjectNode(), null)
                .path("elasticConfigured").asBoolean();
    }

    static Ref ref(JsonNode profile, String field) {
        JsonNode node = profile.path(field);
        return new Ref(node.path("id").asText(), node.path("version").asInt());
    }

    Actor grant(Base base) throws Exception {
        var p = base.profile();
        if (!p.path("enabled").asBoolean()) throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        var owner = store.actor(new WorkspacePrincipal(base.tenant(), base.space(), p.path("owner").asText()));
        if (!base.manages(owner)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
        return owner;
    }

    // A trial may pin a chat model, never an embedding model or another user's deployment.
    void validateQueryModel(Actor actor, Base base, JsonNode input) throws Exception {
        var query = input.path("queryProcessing");
        if (query.isMissingNode()) return;
        if (!base.profile().path("enabled").asBoolean()) throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        if (!query.has("generation")) return;
        if (!base.manages(actor)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
        var chat = ref(query, "generation");
        if (models.options(actor).stream().noneMatch(m -> m.chat() && m.id().equals(chat.id())
                && m.version() == chat.version())) throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
    }

    void validateFile(Actor actor, Base base, JsonNode plan) throws Exception {
        validateFile(actor, base, plan, false);
    }

    void validateFile(Actor actor, Base base, JsonNode plan, boolean preview) throws Exception {
        if (plan.isMissingNode()) return;
        // A preview of an unconfigured or disabled library may invoke only an explicitly
        // selected caller-owned segmenter. It creates no grant and writes no files.
        boolean firstPreview = preview && !base.profile().path("enabled").asBoolean();
        boolean enabled = base.profile().path("enabled").asBoolean() || firstPreview;
        KnowledgePolicy.validate(plan, enabled);
        boolean semantic = "semantic".equals(plan.at("/chunking/mode").asText());
        boolean images = plan.path("multimodal").asBoolean();
        if (firstPreview && semantic && !plan.has("segmentation"))
            throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        if (plan.has("segmentation") && !semantic || plan.has("vision") && !images
                || images && !enabled || plan.has("generation") != KnowledgePolicy.enabled(plan, KnowledgePolicy.BUILD))
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        if (images && !plan.has("vision") && !firstPreview && !nativeImages(base))
            throw fail(422, "KNOWLEDGE_MULTIMODAL_REQUIRED");
        if (!plan.has("generation") && !plan.has("vision") && !plan.has("segmentation")) return;
        var options = models.options(actor);
        for (String field : List.of("generation", "vision", "segmentation")) {
            if (!plan.has(field)) continue;
            var selected = ref(plan, field);
            if (options.stream().noneMatch(o -> o.id().equals(selected.id()) && o.version() == selected.version()
                    && switch (field) {
                        case "generation" -> o.chat();
                        case "vision" -> o.vision();
                        default -> o.embedding();
                    })) throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        }
    }

    JsonNode preview(Actor actor, Base base, JsonNode input, byte[] bytes) throws Exception {
        var plan = input.path("processing");
        var request = JSON.createObjectNode().put("name", input.path("name").asText()).put("content", bytes)
                .put("parentChild", plan.path("parentChild").asBoolean())
                .put("batchSize", plan.at("/vector/batchSize").asInt(10));
        request.set("chunking", plan.path("chunking"));
        return client.invoke("preview", actor.principal(), request, (operation, args) -> {
            if (operation.equals("progress")) return JSON.createObjectNode().put("saved", true);
            if (!operation.equals("embed") || !args.path("segment").asBoolean()
                    || !"semantic".equals(plan.at("/chunking/mode").asText()) || !args.path("texts").isArray()
                    || args.path("texts").isEmpty() || args.path("texts").size() > 10)
                throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
            var current = store.snapshot(actor, base.id()).base();
            if (!current.manages(actor) || !current.profile().path("revision").equals(base.profile().path("revision")))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            var batch = new ArrayList<Input>();
            for (var value : args.path("texts")) {
                if (!value.isTextual() || value.asText().length() > KnowledgeProtocol.MAX_CHUNK_CHARS) throw fail(400, "KNOWLEDGE_MODEL_INPUT");
                batch.add(new Input(value.asText(), ""));
            }
            var selected = plan.has("segmentation") ? ref(plan, "segmentation") : ref(current.profile(), "embedding");
            var owner = plan.has("segmentation") ? actor : grant(current);
            return JSON.createObjectNode().set("vectors", JSON.valueToTree(models.embed(owner, selected, batch, false)));
        });
    }

    private boolean nativeImages(Base base) throws Exception {
        var p = base.profile();
        if (!p.path("enabled").asBoolean()) return false;
        if (p.has("nativeImage")) return p.path("nativeImage").asBoolean();
        if (!p.path("multimodal").asBoolean()) return false;
        var selected = ref(p, "embedding");
        return models.options(grant(base)).stream().anyMatch(o -> o.id().equals(selected.id())
                && o.version() == selected.version() && o.embedding() && o.multimodal());
    }

    ObjectNode view(Actor actor, Snapshot snapshot, JsonNode settings) throws Exception {
        var base = snapshot.base();
        var p = base.profile();
        boolean manage = base.manages(actor);
        var result = JSON.createObjectNode().put("revision", p.path("revision").asText("0"))
                .put("enabled", p.path("enabled").asBoolean())
                .put("parentChild", p.path("parentChild").asBoolean(true))
                .put("multimodal", p.path("multimodal").asBoolean())
                .put("elastic", p.path("elastic").asBoolean())
                .put("elasticConfigured", settings.path("elasticConfigured").asBoolean())
                .put("autoQuerySupported", true)
                .put("queryTrialSupported", true)
                .put("queryConfigured", p.has("generation"))
                .put("canConfigure", manage);
        for (var field : KnowledgePolicy.SETTINGS)
            if (p.has(field)) result.set(field, field.equals("retrieval") ? KnowledgePolicy.retrieval(p) : p.get(field));
        var options = result.putArray("models");
        if (manage) {
            result.put("nativeImage", nativeImages(base));
            for (String field : KnowledgePolicy.MODELS) {
                String owner = p.path("owner").asText();
                if (field.equals("generation")) owner = p.path("queryOwner").asText(owner);
                if (p.has(field) && actor.userId().equals(owner)) result.set(field, p.get(field));
            }
            var available = models.options(actor);
            for (var option : available) options.add(JSON.valueToTree(option));
            KnowledgePolicy.queryDefaults(base, result, available);
            var summary = summaries.read(snapshot);
            if (!summary.isBlank()) result.put("librarySummary", summary);
        }
        return result;
    }

    JsonNode configure(Actor actor, String id, String key, JsonNode input) throws Exception {
        var current = store.snapshot(actor, id).base();
        if (!current.manages(actor)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
        boolean enabled = input.path("shareWithTenant").asBoolean();
        ObjectNode next = input.deepCopy();
        var available = enabled ? models.options(actor) : List.<KnowledgeModels.Option>of();
        if (enabled) KnowledgePolicy.queryDefaults(current, next, available);
        KnowledgePolicy.validate(next, enabled);
        next.remove("shareWithTenant");
        if (input.has("retrieval")) next.set("retrieval", KnowledgePolicy.retrieval(input));
        next.put("enabled", enabled).put("owner", actor.userId());
        var old = current.profile();
        // A retrieval-only save must not erase the settings of pre-file-plan documents.
        boolean searchOnly = input.has("retrieval") && !input.has("chunking") && !input.has("vector")
                && KnowledgePolicy.BUILD.stream().noneMatch(input.path("enrichment")::has);
        if (searchOnly) {
            for (var keyName : List.of("chunking", "vector"))
                if (old.has(keyName)) next.set(keyName, old.get(keyName));
            if (old.has("legacyBuild")) next.set("legacyBuild", old.get("legacyBuild"));
            else if (old.has("generation") && KnowledgePolicy.enabled(old, KnowledgePolicy.BUILD)) {
                var legacy = next.putObject("legacyBuild");
                legacy.set("generation", old.get("generation"));
                legacy.set("owner", old.path("owner"));
                legacy.set("enrichment", old.path("enrichment"));
            }
        }
        if (enabled) {
            boolean nativeImage = false;
            for (String field : KnowledgePolicy.MODELS) {
                if (!next.has(field)) continue;
                var ref = ref(next, field);
                var option = available.stream()
                        .filter(o -> o.id().equals(ref.id()) && o.version() == ref.version())
                        .filter(o -> switch (field) {
                            case "embedding" -> o.embedding();
                            case "vision" -> o.vision();
                            case "generation" -> o.chat();
                            default -> o.rerank();
                        }).findFirst().orElseThrow(() -> fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE"));
                if (field.equals("embedding")) nativeImage = option.multimodal();
            }
            next.put("nativeImage", nativeImage);
            if (input.has("vision") && !input.path("multimodal").asBoolean()
                    || input.path("multimodal").asBoolean() && !input.has("vision") && !nativeImage)
                throw fail(422, "KNOWLEDGE_MULTIMODAL_REQUIRED");
            boolean configured = elastic(actor);
            if (!configured && input.path("elastic").asBoolean()) throw fail(422, "KNOWLEDGE_ES_UNAVAILABLE");
            next.put("elastic", configured);
            // Parent expansion and reranking are query-time choices, not embedding changes.
            // A text-only library has no legacy visual vectors to invalidate when
            // its first picture adds a query captioner. File plans pin their own vision model.
            boolean firstCaptioner = !old.path("multimodal").asBoolean() && !old.has("vision")
                    && next.has("vision") && next.path("multimodal").asBoolean();
            boolean keepIndex = searchOnly && old.path("enabled").asBoolean() && old.has("modelKey")
                    && old.path("owner").equals(next.path("owner"))
                    && old.path("embedding").equals(next.path("embedding"))
                    && (firstCaptioner || old.path("vision").equals(next.path("vision"))
                            && old.path("multimodal").equals(next.path("multimodal")));
            next.put("modelKey", keepIndex ? old.path("modelKey").asText() : KnowledgePolicy.modelKey(next));
        }
        return store.mutations.once(actor, "knowledge/processing/" + id, key, input, c -> {
            var base = store.base(c, actor, id, true);
            var previous = base.profile();
            if (!previous.path("revision").asText("0").equals(input.path("revision").asText()))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            store.writeState(c, actor, KnowledgeStore.PROFILE, id, previous, next);
            return JSON.createObjectNode().put("saved", true);
        });
    }

    static JsonNode ready(JsonNode index) {
        return "ready".equals(index.path("status").asText()) ? index : index.path("previous");
    }

    static JsonNode active(Base base, Doc file) {
        var candidate = ready(file.index());
        if (base.profile().path("enabled").asBoolean()
                && candidate.path("modelKey").asText().equals(base.profile().path("modelKey").asText())
                && file.version().equals(candidate.path("version").asText())) return candidate;
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    static boolean running(JsonNode state) {
        return Set.of("pending", "processing").contains(state.path("status").asText())
                && System.currentTimeMillis() - state.path("updated").asLong() < STALE_MS;
    }

    static String chunkRevision(Base base, Doc file) {
        // Semantic boundaries can change even when the original file revision does not.
        return io.agentstudio.platform.identity.Passwords.digest(file.version() + ":"
                + active(base, file).path("generation").asText(""));
    }

    static ObjectNode document(Base base, Doc file) {
        return document(base, file, null);
    }

    static ObjectNode document(Base base, Doc file, Actor viewer) {
        var state = file.index();
        var view = file.view().put("chunkRevision", chunkRevision(base, file));
        var published = active(base, file);
        if (published.has("chunkCount")) view.set("chunkCount", published.get("chunkCount"));
        if (published.has("enrichmentFailures")) view.set("enrichmentFailures", published.get("enrichmentFailures"));
        if (published.has("dimensions")) view.set("dimensions", published.get("dimensions"));
        view.put("chunkMode",file.data().path("parsedMode").asText("auto"));
        if (file.data().has("processing")) {
            ObjectNode plan = file.data().get("processing").deepCopy();
            if (viewer == null || !base.manages(viewer) || !viewer.userId().equals(file.data().path("processingOwner").asText()))
                plan.remove(List.of("segmentation", "vision", "generation"));
            view.set("processing", plan);
        }
        if (file.data().path("manual").asBoolean()) view.put("manual", true);
        for (String key : List.of("indexStage", "indexProgress", "processingMs", "usage"))
            if (state.has(key)) view.set(key, state.get(key));
        if (!base.profile().path("enabled").asBoolean()) return view.put("indexStatus", "unconfigured");
        if (file.image() && !KnowledgePolicy.effective(base.profile(), file.data()).path("multimodal").asBoolean())
            return view.put("indexStatus", "unconfigured").put("indexError", "KNOWLEDGE_MULTIMODAL_REQUIRED");
        if (!base.profile().path("modelKey").equals(state.path("modelKey"))
                || !file.version().equals(state.path("version").asText()))
            return view.put("indexStatus", "outdated");
        var status = state.path("status").asText();
        if (Set.of("pending", "processing").contains(status) && !running(state))
            return view.put("indexStatus", "paused");
        if (status.equals("ready") && base.profile().path("elastic").asBoolean()
                && !state.path("elastic").asBoolean()) status = "outdated";
        if (state.has("error")) view.set("indexError", state.path("error"));
        return view.put("indexStatus", status);
    }

    record Job(WorkspacePrincipal principal, String base, String file, String generation, String attempt) {
        boolean owns(JsonNode state) {
            return generation.equals(state.path("generation").asText()) && attempt.equals(state.path("attempt").asText());
        }
    }

    // Reading the queue must remain possible even if the worker is temporarily unreachable.
    String workerId(Actor actor) {
        try {
            return client.invoke("settings", actor.principal(), JSON.createObjectNode(), null).path("workerId").asText("");
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            return "";
        }
    }

    static boolean paused(KnowledgeStore store, JsonNode state, String worker) {
        String status = state.path("status").asText();
        if ("paused".equals(status)) return true;
        return Set.of("pending", "processing").contains(status)
                && (!running(state) || !store.processingInstance.equals(state.path("platformId").asText())
                || !worker.isEmpty() && state.hasNonNull("workerId") && !worker.equals(state.get("workerId").asText()));
    }

    static boolean compatible(Base base, Doc doc) {
        var index = doc.index();
        var profile = base.profile();
        return profile.path("enabled").asBoolean() && doc.version().equals(index.path("version").asText())
                && profile.path("modelKey").equals(index.path("modelKey"))
                && (index.has("buildKey") ? buildKey(base, doc).equals(index.path("buildKey").asText())
                        : profile.path("revision").equals(index.path("profileRevision")));
    }

    // Only processing inputs invalidate a running job. Retrieval settings have their own revision.
    private static String buildKey(Base base, Doc file) {
        var effective = KnowledgePolicy.effective(base.profile(), file.data());
        var key = JSON.createObjectNode();
        for (var field : List.of("owner","modelKey","elastic","embedding","multimodal","vision","segmentation",
                "vector","chunking")) if (effective.has(field)) key.set(field, effective.get(field));
        if (KnowledgePolicy.enabled(effective, KnowledgePolicy.BUILD)) {
            key.set("generation", effective.path("generation"));
            for (String field : KnowledgePolicy.BUILD) key.put(field, effective.path("enrichment").path(field).asBoolean());
        }
        var ordered = JSON.convertValue(key, new com.fasterxml.jackson.core.type.TypeReference<TreeMap<String,Object>>() {});
        try {
            return io.agentstudio.platform.identity.Passwords.digest(JSON.writer()
                    .with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(ordered));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw fail(409,"KNOWLEDGE_INDEX_INVALID");
        }
    }

    JsonNode resume(Actor actor, String id, String doc, String key, JsonNode input) throws Exception {
        String worker = workerId(actor);
        if (worker.isEmpty()) throw fail(503, "KNOWLEDGE_UNAVAILABLE");
        var job = new Job[1];
        var result = store.mutations.once(actor, "knowledge/resume/" + id + "/" + doc, key, input, c -> {
            var snapshot = store.snapshot(c, actor, id, true);
            var base = snapshot.base();
            if (!base.manages(actor)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
            var file = snapshot.doc(doc);
            var old = file.index();
            if (!input.path("generation").equals(old.path("generation"))
                    || !input.path("revision").equals(old.path("revision"))
                    || !file.version().equals(old.path("version").asText()))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            // A failed attempt may have incomplete artefacts. Start a fresh generation from
            // the saved document, preserving its edits and the last published index.
            if ("failed".equals(old.path("status").asText())) {
                job[0] = queue(store, c, actor, base, file);
                return JSON.createObjectNode().put("accepted", true);
            }
            if (!compatible(base, file)) throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            if (!paused(store, old, worker)) throw fail(409,"KNOWLEDGE_INDEX_BUSY");
            ObjectNode next = old.deepCopy();
            next.remove(List.of("error","callBatch","activeItem"));
            next.put("platformId",store.processingInstance).put("workerId",worker)
                    .put("attempt",id()).put("profileRevision",base.profile().path("revision").asText())
                    .put("status","pending").put("indexStage","pending")
                    .put("queued",System.currentTimeMillis()).put("resumes",old.path("resumes").asInt()+1);
            store.writeState(c,actor,KnowledgeStore.INDEX,doc,old,next);
            job[0] = new Job(actor.principal(),id,doc,next.path("generation").asText(),next.path("attempt").asText());
            return JSON.createObjectNode().put("accepted",true);
        });
        submit(job[0]);
        return result;
    }

    static Job queue(KnowledgeStore store, Connection c, Actor actor, Base base, Doc file) throws Exception {
        var profile = KnowledgePolicy.effective(base.profile(), file.data());
        if (!profile.path("enabled").asBoolean()) throw fail(422, "KNOWLEDGE_MODEL_UNAVAILABLE");
        if (file.image() && !profile.path("multimodal").asBoolean())
            throw fail(422, "KNOWLEDGE_MULTIMODAL_REQUIRED");
        if (running(file.index()) && compatible(base, file))
            throw fail(409, "KNOWLEDGE_INDEX_BUSY");
        var state = JSON.createObjectNode().put("generation", id()).put("version", file.version())
                .put("platformId",store.processingInstance).put("attempt",id()).put("buildKey",buildKey(base,file))
                .put("profileRevision", profile.path("revision").asText())
                .put("modelKey", profile.path("modelKey").asText()).put("status", "pending")
                .put("started", System.currentTimeMillis()).put("indexStage", "pending").put("indexProgress", 0);
        var previous = ready(file.index());
        if (!previous.isMissingNode()) state.set("previous", previous);
        store.writeState(c, actor, KnowledgeStore.INDEX, file.id(), file.index(), state);
        return new Job(actor.principal(), base.id(), file.id(), state.path("generation").asText(), state.path("attempt").asText());
    }

    JsonNode reindex(Actor actor, String id, String doc, String key, JsonNode input) throws Exception {
        var job = new Job[1];
        var result = store.mutations.once(actor, "knowledge/reindex/" + id + "/" + doc, key, input, c -> {
            var state = store.snapshot(c, actor, id, true);
            job[0] = queue(store, c, actor, state.base(), state.doc(doc));
            return JSON.createObjectNode().put("accepted", true);
        });
        submit(job[0]);
        return result;
    }

    void submit(Job job) {
        if (job == null) return;
        try {
            var build = new Build(job);
            var result = client.invoke("build", job.principal(), JSON.createObjectNode(), build);
            if (!result.path("accepted").asBoolean()) failed(job, "KNOWLEDGE_INDEX_BUSY");
            else if (result.hasNonNull("workerId")) {
                try {
                    build.bindWorker(result.get("workerId"));
                } catch (Exception unavailable) {
                    LOG.warn("Knowledge queue owner update unavailable");
                }
            }
        } catch (Exception rejected) {
            if (rejected instanceof InterruptedException) Thread.currentThread().interrupt();
            failed(job, "KNOWLEDGE_INDEX_BUSY");
        }
    }

    private record Work(Base base, Doc file, ObjectNode state) {}

    private Work transition(Job job, String status, ObjectNode completed, String error, String worker) throws Exception {
        var actor = store.actor(job.principal());
        return store.resources.db.tx(c -> {
            var snapshot = store.snapshot(c, actor, job.base(), true);
            var file = snapshot.doc(job.file());
            var old = file.index();
            if (!job.owns(old)
                    || !file.version().equals(old.path("version").asText())
                    || !Set.of("pending", "processing").contains(old.path("status").asText()))
                return null;
            if (status.equals("processing") && !"pending".equals(old.path("status").asText())) return null;
            boolean changed = !compatible(snapshot.base(), file);
            ObjectNode state = (changed || completed == null) ? old.deepCopy() : completed;
            state.remove(List.of("callBatch","activeItem"));
            if (changed) {
                state.put("status", "outdated");
            } else {
                state.put("status", status);
                if ("processing".equals(status)) {
                    state.put("workerId",worker).put("indexStage",state.path("nextStage").asText("parse"))
                            .put("indexProgress", state.path("checkpointProgress").asInt(5));
                } else if ("paused".equals(status)) {
                    state.put("indexStage","paused");
                }
                else state.put("indexStage", status)
                        .put("processingMs", Math.max(0, System.currentTimeMillis() - old.path("started").asLong()));
                if ("ready".equals(status)) state.put("indexProgress", 100);
                if (error != null) state.put("error", error);
                if (status.equals("ready")) {
                    state.remove(List.of("previous","workerId","platformId","attempt","parseBytes","visionBytes",
                            "nextStage","checkpointProgress","indexed","buildKey","queued"));
                    KnowledgeStore.capacity(snapshot, file, state);
                }
            }
            store.writeState(c, actor, KnowledgeStore.INDEX, file.id(), old, state);
            return changed ? null : new Work(snapshot.base(), file, state);
        });
    }

    private void updateProgress(Job job, String stage, int percent, ObjectNode checkpoint, JsonNode calls, JsonNode item) throws Exception {
        var actor = store.actor(job.principal());
        store.resources.db.tx(c -> {
            var source = store.snapshot(c, actor, job.base(), true);
            var old = source.doc(job.file()).index();
            if (!job.owns(old)
                    || !"processing".equals(old.path("status").asText())
                    || !compatible(source.base(), source.doc(job.file())))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            if (checkpoint != null || percent > old.path("indexProgress").asInt() || item != null || !calls.isEmpty()) {
                ObjectNode next = old.deepCopy();
                next.remove(List.of("activeItem","callBatch"));
                if (!calls.isEmpty()) next.put("callBatch",JSON.writeValueAsString(calls));
                if (item != null) next.set("activeItem",item);
                if (checkpoint != null) {
                    for (String field : CHECKPOINT_FIELDS)
                        if (checkpoint.has(field)) next.set(field, checkpoint.get(field));
                    next.put("nextStage",stage).put("checkpointProgress",percent);
                }
                next.put("indexStage", stage).put("indexProgress", percent);
                store.writeState(c, actor, KnowledgeStore.INDEX, job.file(), old, next);
            }
            return null;
        });
    }

    private void failed(Job job, String code) {
        try {
            transition(job, "KNOWLEDGE_INDEX_BUSY".equals(code) ? "paused" : "failed", null, code, null);
        } catch (Exception unavailable) {
            LOG.warn("Knowledge job status update unavailable");
        }
    }

    private static ObjectNode projection(JsonNode state) {
        var out = JSON.createObjectNode();
        for (var field : List.of("generation", "dimensions", "modelKey", "vectorBytes", "elastic", "lanes", "chunkCount"))
            if (state.has(field)) out.set(field, state.get(field));
        if (state.has("caption")) out.put("caption", true);
        return out;
    }

    private static ObjectNode snapshot(Base base, List<Doc> files) {
        var out = JSON.createObjectNode();
        var library = out.putObject("base").put("tenant", base.tenant()).put("id", base.id());
        var p = library.putObject("profile");
        for (String field : List.of("enabled", "multimodal", "parentChild", "elastic", "modelKey"))
            if (base.profile().has(field)) p.set(field, base.profile().get(field));
        for (String field : KnowledgePolicy.SETTINGS)
            if (base.profile().has(field)) p.set(field, field.equals("retrieval")
                    ? KnowledgePolicy.retrieval(base.profile()) : base.profile().get(field));
        for (String field : List.of("vision", "rerank", "generation"))
            if (base.profile().has(field)) p.put(field, true);
        var documents = out.putArray("files");
        for (var doc : files) {
            var d = documents.addObject().put("id", doc.id()).put("revision", doc.revision())
                    .put("version", doc.version());
            var data = d.putObject("data");
            for (String field : List.of("mimeType", "chunkCount", "chunkSet"))
                if (doc.data().has(field)) data.set(field, doc.data().get(field));
            var published = active(base, doc);
            if (published.isMissingNode()) data.put("indexStatus", document(base, doc).path("indexStatus").asText());
            if (published.has("chunkCount")) data.set("chunkCount", published.get("chunkCount"));
            data.put("parentChild", KnowledgePolicy.effective(base.profile(), doc.data()).path("parentChild").asBoolean(true));
            var config = KnowledgePolicy.chunking(base.profile(), doc.data());
            if (doc.data().has("parentStarts")) config.set("parentStarts", doc.data().get("parentStarts"));
            data.set("chunking", config);
            if (doc.data().path("manual").asBoolean()) data.put("manual", true);
            d.set("index", projection(published));
        }
        return out;
    }

    JsonNode read(WorkspacePrincipal principal, Snapshot snapshot, String action, ObjectNode input)
            throws Exception {
        var source = snapshot(snapshot.base(), snapshot.files());
        if ("search".equals(action) && input.path("imageDataUrl").asText().isEmpty()) {
            var summary = summaries.read(snapshot);
            if (!summary.isBlank()) ((ObjectNode) source.at("/base/profile")).put("librarySummary", summary);
        }
        input.set("snapshot", source);
        var usage = new KnowledgeUsage();
        var reply = client.invoke(action, principal, input, (operation, args) -> {
            var base = snapshot.base();
            if (operation.equals("entries")) {
                var doc = snapshot.doc(required(args, "doc", 64));
                return artifacts.entries(base, doc);
            }
            if (operation.equals("read-vectors")) {
                var doc = snapshot.doc(required(args, "doc", 64));
                var index = active(base, doc);
                if (!index.has("generation")) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
                return JSON.createObjectNode().put("content", files.read(location(base, index),
                        "vectors", index.path("vectorBytes").asInt()));
            }
            if (!"search".equals(action)) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
            return usage.collect(() -> inference(principal, base, operation, args, null));
        });
        if ("search".equals(action) && reply instanceof ObjectNode out) out.set("usage", usage.snapshot());
        return reply;
    }

    private JsonNode inference(WorkspacePrincipal principal, Base base, String operation, JsonNode input, Job job)
            throws Exception {
        var profile = base.profile();
        // No caller-supplied model ids or credentials. Revoke even outstanding grants on a change.
        var actor = store.actor(principal);
        var current = store.snapshot(actor, base.id());
        if (job == null ? !current.base().profile().path("revision").equals(profile.path("revision"))
                : !current.base().manages(actor) || !job.owns(current.doc(job.file()).index())
                || !compatible(current.base(), current.doc(job.file())))
            throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
        var owner = grant(current.base());
        boolean segment = operation.equals("embed") && input.path("segment").asBoolean();
        if (segment && job == null) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
        if (job != null) {
            var data = current.doc(job.file()).data();
            profile = KnowledgePolicy.effective(profile, data);
            if (!data.has("processing") && profile.has("legacyBuild") && operation.equals("generate")) {
                owner = store.actor(new WorkspacePrincipal(base.tenant(), base.space(), profile.at("/legacyBuild/owner").asText()));
                if (!current.base().manages(owner)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
            }
            if (data.has("processing") && (operation.equals("generate") || operation.equals("describe")
                    || segment && profile.has("segmentation"))) {
                owner = store.actor(new WorkspacePrincipal(base.tenant(), base.space(), data.path("processingOwner").asText()));
                if (!current.base().manages(owner)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
            }
        }
        var out = JSON.createObjectNode();
        switch (operation) {
            case "generate" -> {
                if (job == null && profile.has("queryOwner")) {
                    owner = store.actor(new WorkspacePrincipal(base.tenant(), base.space(), profile.get("queryOwner").asText()));
                    if (!current.base().manages(owner)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
                }
                if (!profile.has("generation") || !KnowledgePolicy.enabled(profile,
                        job == null ? KnowledgePolicy.QUERY : KnowledgePolicy.BUILD))
                    throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                return out.put("text", models.generate(owner, ref(profile, "generation"),
                        required(input, "prompt", 16000)));
            }
            case "describe" -> {
                if (!profile.has("vision")) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                return out.put("text", models.describe(owner, ref(profile, "vision"),
                        required(input, "image", 12 * 1024 * 1024)));
            }
            case "embed", "rerank" -> {
                var texts = new ArrayList<String>();
                for (var text : input.path("texts")) {
                    if (!text.isTextual() || text.asText().length() > 16000)
                        throw fail(400, "KNOWLEDGE_MODEL_INPUT");
                    texts.add(text.asText());
                }
                if (operation.equals("rerank")) {
                    if (job != null || !profile.has("rerank")) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                    return out.set("scores", JSON.valueToTree(models.rerank(owner, ref(profile, "rerank"),
                            required(input, "query", 2048), texts)));
                }
                String image = input.path("image").asText("");
                int maximum = job != null ? 10 : image.isEmpty() && profile.at("/enrichment/queryPolicy").isObject() ? 7 : 1;
                if (texts.isEmpty() || texts.size() > maximum
                        || job == null && texts.stream().anyMatch(value -> value.length() > 2048)
                        || !image.isEmpty() && !profile.path("multimodal").asBoolean())
                    throw fail(400, "KNOWLEDGE_MODEL_INPUT");
                if (segment && (!image.isEmpty() || !"semantic".equals(profile.at("/chunking/mode").asText())))
                    throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                String model = segment && profile.has("segmentation") ? "segmentation" : "embedding";
                var batch = texts.stream().map(text -> new Input(text, image)).toList();
                return out.set("vectors", JSON.valueToTree(models.embed(owner, ref(profile, model),
                        batch, job == null)));
            }
            default -> throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
        }
    }

    private static final List<String> CHECKPOINT_FIELDS = List.of("parseBytes", "visionBytes", "pictureSizes",
            "featureBytes", "chunkCount", "enrichmentFailures", "featureTotals", "vectorBytes", "dimensions", "lanes", "indexed", "usage");

    private final class Build implements KnowledgeProtocol.Callback {
        private final Job job;
        private final KnowledgeUsage usage = new KnowledgeUsage();
        private Work work;
        private boolean written, ended;
        private String material = "";
        private final com.fasterxml.jackson.databind.node.ArrayNode calls = JSON.createArrayNode();
        private final Map<String, List<KnowledgeModels.Option>> options = new HashMap<>();
        private String stage;
        private int percent;

        private void advance(String next,int progress,ObjectNode saved,JsonNode item) throws Exception {
            updateProgress(job,next,progress,saved,calls,item);
            calls.removeAll();
            stage = next;
            percent = progress;
        }

        // Never persist prompt text, image bytes, model output, credentials or model identifiers.
        private JsonNode modelCall(String op, JsonNode args, JsonNode plan, Base summaryBase) throws Exception {
            String model = switch (op) {
                case "generate" -> "generation";
                case "describe" -> "vision";
                default -> args.path("segment").asBoolean() && plan.has("segmentation") ? "segmentation" : "embedding";
            };
            var ref = ref(plan,model);
            var call = JSON.createObjectNode().put("op",summaryBase == null ? op : "summary").put("time",System.currentTimeMillis())
                    .put("stage",stage).put("count",Math.max(1,args.path("texts").size()));
            if (args.path("chunk").asInt()>0) call.put("chunk",args.path("chunk").asInt());
            if (ref.version()>0) call.put("version", ref.version());
            String owner = model.equals("embedding") || summaryBase != null ? plan.path("owner").asText()
                    : work.file().data().path("processingOwner").asText(plan.path("owner").asText());
            if (!options.containsKey(owner)) {
                try {
                    var base = work.base();
                    var actor = store.actor(new WorkspacePrincipal(base.tenant(),base.space(),owner));
                    options.put(owner,base.manages(actor)?models.options(actor):List.of());
                } catch (Exception unavailable) {
                    if (unavailable instanceof InterruptedException) throw unavailable;
                    options.put(owner,List.of());
                }
            }
            for (var option : options.get(owner))
                if (option.id().equals(ref.id()) && option.version()==ref.version())
                    call.put("model",option.name());
            var before = usage.snapshot();
            Exception primary = null;
            try {
                // The library summary uses the library's query grant, independent of the
                // per-file chunk generation model. Only the platform constructs that prompt.
                var result = usage.collect(() -> summaryBase == null
                        ? inference(job.principal(), work.base(), op, args, job)
                        : inference(job.principal(), summaryBase, op, args, null));
                if (result.has("vectors")) call.put("dimensions",result.at("/vectors/0").size());
                if (result.has("text")) call.put("chars",result.get("text").asText().length());
                return result;
            } catch (Exception failure) {
                primary = failure;
                call.put("failed",true);
                throw failure;
            } finally {
                var after = usage.snapshot();
                if (after.path("reported").asInt()>before.path("reported").asInt())
                    call.put("tokens",after.path("tokens").asLong()-before.path("tokens").asLong());
                call.put("ms",Math.max(0,System.currentTimeMillis()-call.path("time").asLong()));
                calls.add(call);
                if (calls.size()>=64) {
                    if (primary == null) {
                        advance(stage,percent,null,null);
                    } else {
                        try {
                            advance(stage,percent,null,null);
                        } catch (Exception flushFailure) {
                            primary.addSuppressed(flushFailure);
                        }
                    }
                }
            }
        }

        Build(Job job) { this.job = job; }

        private void updateSummary(ObjectNode state) throws Exception {
            try {
                var actor = store.actor(job.principal());
                var current = store.snapshot(actor, job.base());
                var file = current.doc(job.file());
                if (!current.base().manages(actor) || !job.owns(file.index()) || !compatible(current.base(), file))
                    return;
                summaries.publish(current, job.file(), state, material, prompt ->
                        modelCall("generate", JSON.createObjectNode().put("prompt", prompt),
                                current.base().profile(), current.base()).path("text").asText());
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception unavailable) {
                // An optional query aid must not prevent publication of valid document vectors.
                LOG.warn("Knowledge summary unavailable, using scoped document topics");
            }
            if (!calls.isEmpty()) advance(stage, percent, null, null);
        }

        // The worker can call begin before the build acknowledgement arrives. Serialize both
        // writes on this attempt, before either transaction takes its first database snapshot.
        synchronized void bindWorker(JsonNode worker) throws Exception {
            if (work != null || ended) return;
            var actor = store.actor(job.principal());
            store.resources.db.tx(c -> {
                var old = store.snapshot(c, actor, job.base(), true).doc(job.file()).index();
                if (job.owns(old) && "pending".equals(old.path("status").asText())
                        && !old.path("workerId").equals(worker)) {
                    ObjectNode next = old.deepCopy();
                    next.set("workerId", worker);
                    store.writeState(c, actor, KnowledgeStore.INDEX, job.file(), old, next);
                }
                return null;
            });
        }

        private ObjectNode counters() {
            var result = usage.snapshot();
            var prior = work.file().index().path("usage");
            result.fieldNames().forEachRemaining(key -> result.put(key, result.path(key).asLong() + prior.path(key).asLong()));
            return result;
        }

        private void commit(String next, int percent) throws Exception {
            work.state().set("usage", counters());
            advance(next,percent,work.state(),null);
        }

        private void checkpoint(String stage, JsonNode args) throws Exception {
            var state = work.state();
            if ("index".equals(stage) && written && work.base().profile().path("elastic").asBoolean()) {
                state.put("indexed",true);
                commit("index",99);
                return;
            }
            if (written || state.has("featureBytes") || !Set.of("parse","vision").contains(stage)
                    || state.has(stage + "Bytes") || "parse".equals(stage) && state.has("visionBytes"))
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            byte[] content = JSON.writeValueAsBytes(args);
            if (content.length > 32 * 1024 * 1024) throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
            files.write(location(work.base(),state),stage,content);
            state.put(stage+"Bytes",content.length);
            var plan = KnowledgePolicy.effective(work.base().profile(), work.file().data());
            if ("parse".equals(stage) && plan.has("vision")) commit("vision",15);
            else if ("vision".equals(stage) && work.file().image() && !KnowledgePolicy.enabled(plan,KnowledgePolicy.BUILD))
                commit("embedding",65);
            else commit("enrichment",30);
        }

        @Override
        public synchronized JsonNode call(String operation, JsonNode args) throws Exception {
            if (ended) throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            var out = JSON.createObjectNode();
            if (operation.equals("fail")) {
                String code = args.path("error").asText();
                if (work != null && !calls.isEmpty()) {
                    try { advance(stage,percent,null,null); }
                    catch (Exception ignored) { LOG.warn("Interrupted build metrics unavailable"); }
                }
                ended = true;
                if (args.path("interrupted").asBoolean()) transition(job,"paused",null,null,null);
                else failed(job, code.matches("KNOWLEDGE_[A-Z_]{1,72}") ? code : "KNOWLEDGE_INDEX_FAILED");
                return out.put("failed", true);
            }
            if (operation.equals("begin") && work == null) {
                work = transition(job, "processing", null, null, required(args, "workerId", 64));
                if (work == null) throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
                var source = snapshot(work.base(), List.of(work.file()));
                var checkpoint = out.putObject("checkpoint");
                for (String field : CHECKPOINT_FIELDS)
                    if (!"usage".equals(field) && work.state().has(field)) checkpoint.set(field,work.state().get(field));
                written = work.state().has("vectorBytes");
                stage = work.state().path("indexStage").asText();
                percent = work.state().path("indexProgress").asInt();
                var plan = work.file().data().path("processing");
                if (!plan.isObject() && work.base().profile().has("legacyBuild")) {
                    var profile = (ObjectNode) source.at("/base/profile");
                    profile.put("generation", true);
                    profile.set("enrichment", work.base().profile().at("/legacyBuild/enrichment"));
                }
                if (plan.isObject()) {
                    var profile = (ObjectNode) source.at("/base/profile");
                    for (String key : List.of("chunking", "vector", "parentChild", "multimodal", "enrichment"))
                        profile.set(key, plan.get(key));
                    profile.remove(List.of("generation", "vision"));
                    for (String key : List.of("generation", "vision")) if (plan.has(key)) profile.put(key, true);
                }
                // Only builders need the previous generation when the model changed.
                var building = (ObjectNode) source.path("files").get(0);
                ((ObjectNode) building.path("data")).set("chunkCount", work.file().data().path("chunkCount"));
                building.set("index", projection(ready(work.file().index())));
                out.set("snapshot", source);
                return out.put("generation", job.generation());
            }
            if (work == null) throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            var file = work.file();
            var state = work.state();
            var build = KnowledgePolicy.effective(work.base().profile(), file.data());
            switch (operation) {
                case "entries" -> {
                    if (!file.id().equals(args.path("doc").asText())) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                    var source = artifacts.source(work.base(), file, true);
                    material = KnowledgeSummaries.material(source.path("entries"));
                    return source;
                }
                case "image" -> {
                    if (!file.image()) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                    return out.put("content", files.original(file));
                }
                case "progress" -> {
                    String stage = args.path("stage").asText();
                    int percent = args.path("percent").asInt(-1);
                    if (!Set.of("parse", "vision", "enrichment", "embedding", "index").contains(stage)
                            || percent < 1 || percent >= 100) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
                    ObjectNode current = null;
                    if ("vision".equals(stage) && args.has("ordinal")) {
                        int ordinal = args.path("ordinal").asInt(), total = args.path("total").asInt();
                        if (ordinal < 1 || ordinal > total || total > 64) throw fail(400,"KNOWLEDGE_INVALID_REQUEST");
                        current = JSON.createObjectNode().put("ordinal",ordinal).put("total",total)
                                .put("chunk",args.path("chunk").asInt());
                    }
                    advance(stage,percent,null,current);
                    return out.put("saved", true);
                }
                case "checkpoint" -> {
                    checkpoint(args.path("stage").asText(),args);
                    return out.put("saved",true);
                }
                case "restore" -> {
                    String stage = args.path("stage").asText();
                    if (!Set.of("parse","vision","features").contains(stage)) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                    String field = "features".equals(stage) ? "featureBytes" : stage+"Bytes";
                    if (!state.has(field)) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
                    var saved = JSON.readTree(files.read(location(work.base(),state),stage,state.path(field).asInt()));
                    if ("features".equals(stage)) material = KnowledgeSummaries.material(saved.path("entries"));
                    return saved;
                }
                case "read-vectors" -> {
                    if (!written || !file.id().equals(args.path("doc").asText())) throw fail(403,"KNOWLEDGE_SCOPE_DENIED");
                    return out.put("content", files.read(location(work.base(),state),"vectors",state.path("vectorBytes").asInt()));
                }
                case "source" -> {
                    if (file.image() || !build.has("vision")) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                    return out.put("content", files.original(file));
                }
                case "write-picture" -> {
                    if (written || file.image() || !build.has("vision"))
                        throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
                    return out.put("index", artifacts.writePicture(work.base(), state, args));
                }
                case "write-features" -> {
                    if (written) throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
                    artifacts.writeFeatures(work.base(), file, state, args);
                    material = KnowledgeSummaries.material(args.path("entries"));
                    var totals = state.putObject("featureTotals");
                    for (var entry : args.path("entries")) {
                        var features = entry.path("enrichment");
                        if (!features.path("summary").asText("").isBlank())
                            totals.put("chunkSummary",totals.path("chunkSummary").asInt()+1);
                        for (String field : List.of("faq","keywords","entities","times"))
                            totals.put(field, totals.path(field).asInt()+features.path(field).size());
                    }
                    commit("embedding",65);
                    return out.put("saved", true);
                }
                case "write-vectors" -> {
                    int dimensions = args.path("dimensions").asInt();
                    byte[] data = args.path("content").binaryValue();
                    int lanes = args.path("lanes").asInt(1);
                    int count = state.path("chunkCount").asInt(file.data().path("chunkCount").asInt());
                    if (lanes < 1 || lanes > MAX_VECTOR_LANES || lanes > 1 && !build.at("/vector/strategy").asText().equals("multi"))
                        throw fail(409, "KNOWLEDGE_INDEX_INVALID");
                    if (written || dimensions < 1 || dimensions > 4096 || data == null
                            || data.length > 32 * 1024 * 1024 || data.length != 4 * dimensions * count * lanes)
                        throw fail(409, "KNOWLEDGE_INDEX_INVALID");
                    files.write(location(work.base(), state), "vectors", data);
                    state.put("vectorBytes", data.length).put("dimensions", dimensions).put("lanes", lanes);
                    written = true;
                    commit("index",90);
                    return out.put("saved", true);
                }
                case "finish" -> {
                    if (!written || !job.generation().equals(args.path("generation").asText()))
                        throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
                    if (file.image() && build.has("vision")) {
                        String caption = required(args, "caption", 800);
                        if (!state.has("featureBytes")) material = caption;
                        state.put("caption", store.resources.encrypt(caption, "knowledge:" + job.generation()));
                    }
                    for (String field : List.of("terms", "postings", "normalizedLength"))
                        state.put(field, Math.max(0, args.path(field).asInt()));
                    if (work.base().profile().path("elastic").asBoolean()) {
                        state.put("elastic", args.path("elastic").asBoolean());
                        if (!state.path("elastic").asBoolean()) state.put("error", "KNOWLEDGE_ES_UNAVAILABLE");
                    }
                    updateSummary(state);
                    state.set("usage", counters());
                    var published = transition(job, "ready", state, null, null);
                    ended = true;
                    if (published == null) {
                        try {
                            var current = store.snapshot(store.actor(job.principal()),job.base()).doc(job.file()).index();
                            out.put("retired",!job.generation().equals(current.path("generation").asText())
                                    || "outdated".equals(current.path("status").asText()));
                        } catch (Failure missing) {
                            if (missing.status == 404 || missing.status == 403) {
                                out.put("retired", true);
                            } else {
                                throw missing;
                            }
                        }
                    }
                    return out.put("published", published != null);
                }
                default -> { return modelCall(operation, args, build, null); }
            }
        }
    }

    void retire(Actor actor, String base, List<Doc> files, boolean deleteBase) {
        var body = JSON.createObjectNode().put("base", base);
        if (deleteBase) {
            body.put("deleteBase", true);
        } else {
            var items = body.putArray("generations");
            for (var doc : files) {
                var state = ready(doc.index());
                if (state.path("elastic").asBoolean()) items.add(projection(state));
            }
            if (items.isEmpty()) return;
        }
        try {
            client.invoke("remove", actor.principal(), body, null);
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Retired knowledge projection cleanup unavailable");
        }
    }
}
