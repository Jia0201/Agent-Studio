package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.concurrent.StudioExecutors.Lane;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.BusinessLinks;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.shard.ModelEventShards;
import io.agentstudio.platform.resources.Resources;

import okhttp3.Call;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Sole writer for ordinary model playground runs. AgentScope owns native Agent execution. */
public final class ModelConversations implements AutoCloseable {
    final Resources resources;
    final Jdbc db;
    final String epoch = id();
    private ModelAssets modelAssets;

    public ModelAssets getModelAssets() {
        return modelAssets;
    }

    public void setModelAssets(ModelAssets value) {
        this.modelAssets = value;
    }

    final ModelAsyncRuns asyncRuns;
    final ThreadPoolExecutor executor;
    final ConcurrentMap<String, Call> calls = new ConcurrentHashMap<>();
    private final ModelRunSnapshots snapshots;
    private final ModelRunExecutor runExecutor;

    static final class Signal {
        volatile long generation;
        int subscribers;
    }

    final ConcurrentMap<String, Signal> signals = new ConcurrentHashMap<>();
    volatile boolean closed;
    static final Set<String> ACTIVE = Set.of("queued", "submitting", "running", "cancel_requested");

    record RunParameters(ObjectNode settings, ModelParameters.Resolved resolved) {}

    ModelConversations(Resources resources) {
        this(resources, 5000, 86400000);
    }

    ModelConversations(Resources resources, long asyncIntervalMs, long asyncWindowMs) {
        this(resources, asyncIntervalMs, asyncWindowMs, StudioExecutors.defaults());
    }

    ModelConversations(Resources resources, long asyncIntervalMs, long asyncWindowMs, StudioExecutors pools) {
        this.resources = resources;
        this.db = resources.db;
        this.executor = pools.workers(Lane.MODEL);
        this.asyncRuns = new ModelAsyncRuns(this, asyncIntervalMs, asyncWindowMs, pools);
        this.snapshots = new ModelRunSnapshots(this, resources);
        this.runExecutor = new ModelRunExecutor(this, resources, db);
    }

    static ObjectNode object() {
        return ConfigurationStore.JSON.createObjectNode();
    }

    static JsonNode parse(String value) throws Exception {
        return value == null || value.isEmpty()
                ? NullNode.instance
                : ConfigurationStore.JSON.readTree(value);
    }

    static String date(long value) {
        return Instant.ofEpochMilli(value).toString();
    }

    static String uuid(JsonNode b, String key) {
        String v = required(b, key, 64);
        try {
            UUID.fromString(v);
        } catch (Exception e) {
            throw fail(400, "INVALID_" + key.toUpperCase(Locale.ROOT));
        }
        return v;
    }

    Map<String, Object> row(Connection c, Accounts.Actor a, String id, boolean lock) throws Exception {
        var r =
                one(
                        c,
                        ModelPollProgress.select()
                                + " WHERE r.id=? AND r.tenant_id=? AND r.space_id=? AND r.user_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        id,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        if (r == null) throw fail(404, "MODEL_RUN_NOT_FOUND");
        return r;
    }

    ObjectNode view(Map<String, Object> r) throws Exception {
        var v =
                object().put("id", text(r, "id"))
                        .put("side", text(r, "side"))
                        .put("status", text(r, "status"))
                        .put("turnId", text(r, "turn_id"))
                        .put("attemptId", text(r, "attempt_id"))
                        .put("text", text(r, "output_text"))
                        .put("createdAt", date(number(r, "created_at")));
        if (r.get("conversation_id") == null) v.putNull("conversationId");
        else v.put("conversationId", text(r, "conversation_id"));
        v.put("branchId", text(r, "side"));
        v.set("snapshot", parse(text(r, "snapshot_json")));
        v.set("result", ModelPollProgress.result(r));
        v.set("usage", parse(text(r, "usage_json")));
        if (r.get("error_code") == null) v.putNull("error");
        else v.put("error", text(r, "error_code"));
        var at =
                object().put("id", text(r, "attempt_id"))
                        .put("status", text(r, "status"))
                        .put("text", text(r, "output_text"))
                        .put("createdAt", date(number(r, "created_at")))
                        .putNull("providerJobId");
        if (v.at("/result/async/jobId").isTextual())
            at.set("providerJobId", v.at("/result/async/jobId"));
        at.set("error", v.get("error"));
        at.set("result", v.get("result"));
        at.set("usage", v.get("usage"));
        at.set("request", parse(text(r, "request_json")));
        var attempts = v.putArray("attempts");
        var previous = parse(text(r, "previous_attempts_json"));
        if (previous.isArray()) previous.forEach(attempts::add);
        attempts.add(at);
        v.set(
                "artifacts",
                v.path("result").path("artifacts").isArray()
                        ? v.path("result").get("artifacts")
                        : ConfigurationStore.JSON.createArrayNode());
        return v;
    }

    JsonNode get(Accounts.Actor a, String id) throws Exception {
        return db.read(
                c -> {
                    var v = view(row(c, a, id, false));
                    return modelAssets != null && modelAssets.generated != null
                            ? modelAssets.generated.enrich(c, a, v)
                            : v;
                });
    }

    Signal subscribe(String id) {
        return signals.compute(
                id,
                (key, current) -> {
                    var result = current == null ? new Signal() : current;
                    result.subscribers++;
                    return result;
                });
    }

    void unsubscribe(String id, Signal signal) {
        signals.computeIfPresent(
                id,
                (key, current) -> {
                    if (current != signal) return current;
                    return --current.subscribers == 0 ? null : current;
                });
    }

    void notifyChange(String id) {
        var signal = signals.get(id);
        if (signal != null)
            synchronized (signal) {
                signal.generation++;
                signal.notifyAll();
            }
    }

    void event(Connection c, String id, String attempt, String type, JsonNode body) throws Exception {
        ModelEventShards.append(c, id, attempt, type, body);
    }

    List<JsonNode> submit(Accounts.Actor a, JsonNode input) throws Exception {
        fields(
                input,
                "idempotencyKey",
                "conversationId",
                "experimentId",
                "assetSessionId",
                "mode",
                "operation",
                "input",
                "attachments",
                "documents",
                "promptTemplate",
                "parameterBase",
                "variants");
        if (input.has("parameterBase")
                && !"provider-default".equals(input.path("parameterBase").textValue()))
            throw fail(400, "INVALID_PARAMETER_BASE");
        if (input.has("attachments") && !input.path("attachments").isArray())
            throw fail(400, "INVALID_ATTACHMENTS");
        String key = uuid(input, "idempotencyKey");
        String text = required(input, "input", 64000);
        String operation = input.path("operation").asText("chat"),
                mode = input.path("mode").asText("conversation");
        if (!operation.equals("chat")
                && !ModelMediaProvider.OPERATIONS.contains(operation)
                && !ModelStructuredProvider.OPERATIONS.contains(operation)
                && !ModelSpeechProvider.OPERATIONS.contains(operation)
                && !operation.equals("video")) throw fail(501, "MODEL_OPERATION_NOT_MIGRATED");
        if (ModelMediaProvider.OPERATIONS.contains(operation)
                && (!mode.equals("experiment") || input.hasNonNull("conversationId")))
            throw fail(400, "IMAGE_EXPERIMENT_REQUIRED");
        if (!Set.of("conversation", "experiment").contains(mode)) throw fail(400, "INVALID_MODE");
        if (input.path("attachments").size() > 0 && modelAssets == null)
            throw fail(503, "ASSET_STORE_UNAVAILABLE");
        if (input.has("documents") && !ModelStructuredProvider.OPERATIONS.contains(operation))
            throw fail(400, "CHAT_DOCUMENTS_UNSUPPORTED");
        if (ModelStructuredProvider.OPERATIONS.contains(operation)
                && (!mode.equals("experiment") || input.hasNonNull("conversationId")))
            throw fail(400, "STRUCTURED_EXPERIMENT_REQUIRED");
        if (ModelSpeechProvider.OPERATIONS.contains(operation)
                && (!mode.equals("experiment") || input.hasNonNull("conversationId")))
            throw fail(400, "SPEECH_EXPERIMENT_REQUIRED");
        var variants = input.path("variants");
        if (!variants.isArray() || variants.isEmpty() || variants.size() > 2)
            throw fail(400, "INVALID_VARIANTS");
        Set<String> sides = new HashSet<>();
        for (var variant : variants) {
            fields(variant, "deploymentId", "side", "parameters", "parameterSettings", "systemPromptTemplate");
            if (variant.has("parameters") && !variant.path("parameters").isObject()
                    || variant.has("parameterSettings") && !variant.path("parameterSettings").isObject())
                throw fail(400, "INVALID_PARAMETER_SETTINGS");
            if (!Set.of("A", "B").contains(variant.path("side").asText())
                    || !sides.add(variant.path("side").asText())) throw fail(400, "INVALID_SIDE");
        }
        record Accepted(List<JsonNode> views, List<String> ids, boolean fresh) {}
        var accepted =
                db.tx(
                        c -> {
                            resources.writeContext(c, a);
                            var previous =
                                    one(
                                            c,
                                            "SELECT"
                                                + " tenant_id,space_id,user_id,request_key,request_json,run_ids"
                                                + " FROM studio_model_submission_view WHERE"
                                                + " tenant_id=? AND space_id=? AND user_id=? AND"
                                                + " request_key=?",
                                            a.tenantId(),
                                            a.spaceId(),
                                            a.userId(),
                                            key);
                            if (previous != null) {
                                if (!parse(text(previous, "request_json")).equals(input))
                                    throw fail(409, "IDEMPOTENCY_CONFLICT");
                                var result = new ArrayList<JsonNode>();
                                for (var id : parse(text(previous, "run_ids")))
                                    result.add(view(row(c, a, id.asText(), false)));
                                return new Accepted(result, List.of(), false);
                            }
                            JsonNode frozen = null;
                            JsonNode effective = input;
                            if (input.hasNonNull("experimentId")) {
                                var experiment =
                                        one(
                                                c,
                                                "SELECT"
                                                    + " id,tenant_id,space_id,user_id,name,snapshot_json,frozen_json,created_at"
                                                    + " FROM studio_model_experiment_view WHERE id=?"
                                                    + " AND tenant_id=? AND space_id=? AND"
                                                    + " user_id=?",
                                                uuid(input, "experimentId"),
                                                a.tenantId(),
                                                a.spaceId(),
                                                a.userId());
                                if (experiment == null) throw fail(404, "EXPERIMENT_NOT_FOUND");
                                frozen = parse(text(experiment, "frozen_json"));
                                effective = parse(text(experiment, "snapshot_json"));
                            }
                            String conversation =
                                    input.hasNonNull("experimentId")
                                            ? null
                                            : input.hasNonNull("conversationId")
                                                    ? uuid(input, "conversationId")
                                                    : null;
                            if (conversation != null) {
                                if (one(
                                                c,
                                                "SELECT id FROM studio_model_conversation_view WHERE"
                                                        + " id=? AND tenant_id=? AND space_id=? AND"
                                                        + " user_id=? FOR UPDATE",
                                                conversation,
                                                a.tenantId(),
                                                a.spaceId(),
                                                a.userId())
                                        == null) throw fail(404, "CONVERSATION_NOT_FOUND");
                                if (one(
                                                c,
                                                "SELECT id FROM studio_model_run_view WHERE"
                                                    + " conversation_id=? AND status IN"
                                                    + " ('queued','submitting','running','cancel_requested')"
                                                    + " LIMIT 1",
                                                conversation)
                                        != null) throw fail(409, "CONVERSATION_BUSY");
                            } else if (mode.equals("conversation")
                                    && !input.hasNonNull("experimentId")) {
                                conversation = id();
                                update(
                                        c,
                                        "INSERT INTO studio_model_conversation_view"
                                            + " (id,tenant_id,space_id,user_id,title,created_at)"
                                            + " VALUES (?,?,?,?,?,?)",
                                        conversation,
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        text.substring(0, Math.min(120, text.length())),
                                        System.currentTimeMillis());
                            }
                            if (input.hasNonNull("assetSessionId")
                                    && one(
                                                    c,
                                                    "SELECT id FROM studio_model_asset_session_view"
                                                            + " WHERE id=? AND tenant_id=? AND"
                                                            + " space_id=? AND user_id=?",
                                                    uuid(input, "assetSessionId"),
                                                    a.tenantId(),
                                                    a.spaceId(),
                                                    a.userId())
                                            == null) throw fail(404, "ASSET_SESSION_NOT_FOUND");
                            String turn = id();
                            var result = new ArrayList<JsonNode>();
                            var ids = new ArrayList<String>();
                            int variantIndex = 0;
                            for (var variant : effective.path("variants")) {
                                String run = id(), attempt = id();
                                var snapshot =
                                        frozen == null
                                                ? snapshot(c, a, variant, input, conversation)
                                                : frozen.path(variantIndex++).deepCopy();
                                if (!snapshot.isObject())
                                    throw fail(400, "INVALID_FROZEN_EXPERIMENT");
                                long now = System.currentTimeMillis();
                                update(
                                        c,
                                        "INSERT INTO studio_model_run_view"
                                            + " (id,tenant_id,space_id,user_id,conversation_id,turn_id,side,status,attempt_id,snapshot_json,output_text,owner_epoch,created_at)"
                                            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                                        run,
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        conversation,
                                        turn,
                                        variant.path("side").asText(),
                                        "queued",
                                        attempt,
                                        Jdbc.document(c, json(snapshot)),
                                        "",
                                        epoch,
                                        now);
                                ModelAttempts.start(c, a, run, attempt, now, snapshot);
                                ModelEventShards.initialQueued(c, run, attempt);
                                result.add(view(row(c, a, run, false)));
                                ids.add(run);
                            }
                            update(
                                    c,
                                    "INSERT INTO studio_model_submission_view"
                                        + " (tenant_id,space_id,user_id,request_key,request_json,run_ids)"
                                        + " VALUES (?,?,?,?,?,?)",
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    key,
                                    Jdbc.document(c, json(input)),
                                    Jdbc.document(c, json(ids)));
                            BusinessLinks.submission(c, a.tenantId(), a.spaceId(), a.userId(), key, node(ids));
                            return new Accepted(result, ids, true);
                        });
        for (var queued : accepted.views())
            if (accepted.fresh()) {
                String id = queued.path("id").asText(), attempt = queued.path("attemptId").asText();
                try {
                    executor.execute(() -> execute(a, id, attempt));
                } catch (RejectedExecutionException e) {
                    finish(a, id, attempt, "failed", "MODEL_QUEUE_FULL", null, null);
                }
            }
        for (var view : accepted.views()) notifyChange(view.path("id").asText());
        return accepted.views();
    }

    RunParameters runParameters(
            JsonNode model, JsonNode variant, JsonNode input, ObjectNode systemTemplate) {
        return snapshots.runParameters(model, variant, input, systemTemplate);
    }

    JsonNode snapshot(
            Connection c, Accounts.Actor a, JsonNode variant, JsonNode input, String conversation)
            throws Exception {
        return snapshots.snapshot(c, a, variant, input, conversation);
    }

    JsonNode speechSnapshot(Connection c, Accounts.Actor actor, JsonNode variant, JsonNode input)
            throws Exception {
        return snapshots.speechSnapshot(c, actor, variant, input);
    }

    ObjectNode template(Connection c, Accounts.Actor a, JsonNode use, String operation)
            throws Exception {
        return snapshots.template(c, a, use, operation);
    }

    void execute(Accounts.Actor a, String id, String expectedAttempt) {
        runExecutor.execute(a, id, expectedAttempt);
    }

    void executeSpeech(Accounts.Actor a, String id, String attempt, JsonNode snap, String secret) {
        runExecutor.executeSpeech(a, id, attempt, snap, secret);
    }

    void executeStructured(
            Accounts.Actor a, String id, String attempt, JsonNode snap, String secret)
            throws Exception {
        runExecutor.executeStructured(a, id, attempt, snap, secret);
    }

    void executeMedia(Accounts.Actor a, String id, String attempt, JsonNode snap, String secret) {
        runExecutor.executeMedia(a, id, attempt, snap, secret);
    }

    boolean repairConfirmedGeneration(Accounts.Actor a, String id, String attempt) throws Exception {
        return runExecutor.repairConfirmedGeneration(a, id, attempt);
    }

    static String archiveError(JsonNode snapshot) {
        return snapshot.path("operation").asText().equals("tts")
                ? "AUDIO_ARCHIVE_FAILED"
                : snapshot.path("operation").asText().equals("video")
                        ? "VIDEO_ARCHIVE_FAILED"
                        : "IMAGE_ARCHIVE_FAILED";
    }

    static void diagnostic(String id, Exception error) {
        java.util.logging.Logger.getLogger(ModelConversations.class.getName())
                .warning(
                        "model.run.persistence_failed runId="
                                + id
                                + " cause="
                                + error.getClass().getSimpleName());
    }

    void progress(Accounts.Actor a, String id, String expectedAttempt, String output) throws Exception {
        runExecutor.progress(a, id, expectedAttempt, output);
    }

    static JsonNode usage(JsonNode raw) {
        var u = object();
        String[][] keys = {
            {"inputTokens", "prompt_tokens", "input_tokens"},
            {"outputTokens", "completion_tokens", "output_tokens"},
            {"totalTokens", "total_tokens", "total_tokens"},
            {"cacheTokens", "cache_read_input_tokens", "cache_read_input_tokens"},
            {"reasoningTokens", "reasoning_tokens", "reasoning_tokens"}
        };
        for (var key : keys) {
            JsonNode value = raw.has(key[1]) ? raw.get(key[1]) : raw.get(key[2]);
            if (value != null && value.isIntegralNumber()) u.put(key[0], value.asText());
            else u.putNull(key[0]);
        }
        for (String key : List.of("images", "audioSeconds", "videoSeconds")) u.putNull(key);
        u.put("totalSource", u.path("totalTokens").isNull() ? "unknown" : "reported")
                .put("source", "provider")
                .put("schemaVersion", 1);
        u.set("raw", raw);
        return u;
    }

    void finish(
            Accounts.Actor a,
            String id,
            String expectedAttempt,
            String status,
            String error,
            String output,
            JsonNode usage)
            throws Exception {
        runExecutor.finish(a, id, expectedAttempt, status, error, output, usage);
    }

    JsonNode cancel(Accounts.Actor a, String id) throws Exception {
        if (db.read(
                c -> ModelAsyncRuns.isSnapshot(parse(text(row(c, a, id, false), "snapshot_json")))))
            return asyncRuns.cancel(a, id);
        String cancelledAttempt =
                db.tx(
                        c -> {
                            resources.writeContext(c, a);
                            var r = row(c, a, id, true);
                            if (ACTIVE.contains(text(r, "status"))) {
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET"
                                            + " status='cancelled',ended_at=?,error_code='LOCAL_WAIT_CANCELLED'"
                                            + " WHERE id=?",
                                        System.currentTimeMillis(),
                                        id);
                                event(
                                        c,
                                        id,
                                        text(r, "attempt_id"),
                                        "cancelled",
                                        object().put("providerCancellationConfirmed", false));
                            }
                            return text(r, "attempt_id");
                        });
        var call = calls.get(cancelledAttempt);
        if (call != null) call.cancel();
        notifyChange(id);
        return get(a, id);
    }

    JsonNode retry(Accounts.Actor a, String id) throws Exception {
        String queuedAttempt =
                db.tx(
                        c -> {
                            resources.writeContext(c, a);
                            var r = row(c, a, id, true);
                            if (!Set.of("succeeded", "failed", "cancelled")
                                    .contains(text(r, "status")))
                                throw fail(409, "MODEL_RETRY_UNSAFE");
                            String conversation = text(r, "conversation_id");
                            if (!conversation.isEmpty()
                                    && one(
                                                    c,
                                                    "SELECT id FROM studio_model_run_view WHERE"
                                                        + " conversation_id=? AND id<>? AND"
                                                        + " ((turn_id<>? AND created_at>=?) OR"
                                                        + " status IN"
                                                        + " ('queued','submitting','running','cancel_requested'))"
                                                        + " LIMIT 1",
                                                    conversation,
                                                    id,
                                                    text(r, "turn_id"),
                                                    number(r, "created_at"))
                                            != null)
                                throw fail(409, "MODEL_RETRY_HISTORY_ADVANCED");
                            var prior = view(r).path("attempts");
                            String attempt = id();
                            ModelAttempts.retry(c, r, prior.size(), attempt);
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET"
                                        + " previous_attempts_json=?,status='queued',attempt_id=?,request_json=NULL,output_text='',result_json=NULL,usage_json=NULL,error_code=NULL,ended_at=NULL,owner_epoch=?"
                                        + " WHERE id=?",
                                    Jdbc.document(c, json(prior)),
                                    attempt,
                                    epoch,
                                    id);
                            event(c, id, attempt, "queued", object().put("explicitRetry", true));
                            return attempt;
                        });
        try {
            executor.execute(() -> execute(a, id, queuedAttempt));
        } catch (RejectedExecutionException e) {
            finish(a, id, queuedAttempt, "failed", "MODEL_QUEUE_FULL", null, null);
        }
        notifyChange(id);
        return get(a, id);
    }

    List<JsonNode> events(Accounts.Actor a, String id, long after) throws Exception {
        return db.read(c -> ModelEventShards.events(c, a, id, after));
    }

    Object conversations(Accounts.Actor a) throws Exception {
        return db.read(
                c -> {
                    var out = new ArrayList<Object>();
                    for (var r :
                            rows(
                                    c,
                                    "SELECT id,tenant_id,space_id,user_id,title,created_at FROM"
                                        + " studio_model_conversation_view WHERE tenant_id=? AND"
                                        + " space_id=? AND user_id=? ORDER BY created_at DESC LIMIT"
                                        + " 200",
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId()))
                        out.add(
                                Map.of(
                                        "id", text(r, "id"),
                                        "title", text(r, "title"),
                                        "createdAt", date(number(r, "created_at"))));
                    return out;
                });
    }

    Object conversation(Accounts.Actor a, String id) throws Exception {
        return db.read(
                c -> {
                    var conv =
                            one(
                                    c,
                                    "SELECT id,tenant_id,space_id,user_id,title,created_at FROM"
                                        + " studio_model_conversation_view WHERE id=? AND tenant_id=?"
                                        + " AND space_id=? AND user_id=?",
                                    id,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId());
                    if (conv == null) throw fail(404, "CONVERSATION_NOT_FOUND");
                    var runs = new ArrayList<JsonNode>();
                    for (var r :
                            rows(
                                    c,
                                    ModelPollProgress.select()
                                            + " WHERE r.conversation_id=? AND r.tenant_id=? AND"
                                            + " r.space_id=? AND r.user_id=? ORDER BY"
                                            + " r.created_at,r.id",
                                    id,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId())) runs.add(view(r));
                    return Map.of(
                            "conversation",
                            Map.of(
                                    "id", id,
                                    "title", text(conv, "title"),
                                    "createdAt", date(number(conv, "created_at"))),
                            "runs",
                            runs);
                });
    }

    Object assetSession(Accounts.Actor a, JsonNode input) throws Exception {
        fields(input, "kind");
        String kind = required(input, "kind", 20);
        if (!Set.of("conversation", "experiment").contains(kind))
            throw fail(400, "INVALID_ASSET_SESSION");
        return db.tx(
                c -> {
                    resources.writeContext(c, a);
                    String id = id();
                    update(
                            c,
                            "INSERT INTO studio_model_asset_session_view"
                                + " (id,tenant_id,space_id,user_id,kind,created_at) VALUES"
                                + " (?,?,?,?,?,?)",
                            id,
                            a.tenantId(),
                            a.spaceId(),
                            a.userId(),
                            kind,
                            System.currentTimeMillis());
                    return Map.of("id", id);
                });
    }

    Object assets(Accounts.Actor a, String id) throws Exception {
        return assets(a, id, null);
    }

    Object assets(Accounts.Actor a, String id, String date) throws Exception {
        if (modelAssets == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
        return modelAssets.list(a, id, date);
    }

    Object experiments(Accounts.Actor a) throws Exception {
        return db.read(
                c -> {
                    var out = new ArrayList<JsonNode>();
                    for (var r :
                            rows(
                                    c,
                                    "SELECT"
                                        + " id,tenant_id,space_id,user_id,name,snapshot_json,frozen_json,created_at"
                                        + " FROM studio_model_experiment_view WHERE tenant_id=? AND"
                                        + " space_id=? AND user_id=? ORDER BY created_at DESC LIMIT"
                                        + " 200",
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId())) {
                        var v =
                                object().put("id", text(r, "id"))
                                        .put("name", text(r, "name"))
                                        .put("createdAt", date(number(r, "created_at")));
                        v.set("snapshot", parse(text(r, "snapshot_json")));
                        v.set("frozen", parse(text(r, "frozen_json")));
                        out.add(v);
                    }
                    return out;
                });
    }

    Object experiment(Accounts.Actor a, JsonNode input) throws Exception {
        fields(input, "name", "snapshot", "runIds");
        String name = required(input, "name", 120);
        if (!input.path("runIds").isArray()
                || input.path("runIds").isEmpty()
                || input.path("runIds").size() > 2
                || input.path("runIds").size() != input.path("snapshot").path("variants").size())
            throw fail(400, "EXPERIMENT_RUNS_REQUIRED");
        return db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var frozen = ConfigurationStore.JSON.createArrayNode();
                    int index = 0;
                    for (var id : input.path("runIds")) {
                        var variant = input.path("snapshot").path("variants").get(index++);
                        var r = row(c, a, id.asText(), false);
                        var snap = parse(text(r, "snapshot_json"));
                        if (!snap.path("input").equals(input.path("snapshot").path("input"))
                                || !snap.path("deploymentId").equals(variant.path("deploymentId"))
                                || !text(r, "side").equals(variant.path("side").asText()))
                            throw fail(400, "EXPERIMENT_RUN_MISMATCH");
                        frozen.add(snap);
                    }
                    String id = id();
                    update(
                            c,
                            "INSERT INTO studio_model_experiment_view"
                                + " (id,tenant_id,space_id,user_id,name,snapshot_json,frozen_json,created_at)"
                                + " VALUES (?,?,?,?,?,?,?,?)",
                            id,
                            a.tenantId(),
                            a.spaceId(),
                            a.userId(),
                            name,
                            Jdbc.document(c, json(input.path("snapshot"))),
                            Jdbc.document(c, json(frozen)),
                            System.currentTimeMillis());
                    return Map.of("id", id);
                });
    }

    /** Single platform process startup fence: previous in-flight requests are never replayed. */
    public void recover() throws Exception {
        runExecutor.recover();
    }

    public void close() {
        closed = true;
        asyncRuns.close();
        calls.values().forEach(Call::cancel);
        StudioExecutors.stop(executor);
        signals.keySet().forEach(this::notifyChange);
    }
}
