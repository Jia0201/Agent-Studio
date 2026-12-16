package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.concurrent.StudioExecutors.Lane;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.parameters.ModelParameters;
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

    static final class Signal {
        volatile long generation;
        int subscribers;
    }

    final ConcurrentMap<String, Signal> signals = new ConcurrentHashMap<>();
    volatile boolean closed;
    static final Set<String> ACTIVE = Set.of("queued", "submitting", "running", "cancel_requested");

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

    Map<String, Object> row(Connection c, Accounts.Actor a, String id, boolean lock)
            throws Exception {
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

    void event(Connection c, String id, String attempt, String type, JsonNode body)
            throws Exception {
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
                "variants");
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
            fields(
                    variant,
                    "deploymentId",
                    "side",
                    "parameters",
                    "parameterSettings",
                    "systemPromptTemplate");
            if (variant.has("parameters") && !variant.path("parameters").isObject()
                    || variant.has("parameterSettings")
                            && !variant.path("parameterSettings").isObject())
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
                                        io.agentstudio.platform.persistence.Jdbc.document(
                                                c, json(snapshot)),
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
                                    io.agentstudio.platform.persistence.Jdbc.document(
                                            c, json(input)),
                                    io.agentstudio.platform.persistence.Jdbc.document(
                                            c, json(ids)));
                            io.agentstudio.platform.persistence.BusinessLinks.submission(
                                    c, a.tenantId(), a.spaceId(), a.userId(), key, node(ids));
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

    JsonNode snapshot(
            Connection c, Accounts.Actor a, JsonNode variant, JsonNode input, String conversation)
            throws Exception {
        if (ModelAsyncRuns.selects(
                resources, c, a, variant, input.path("operation").asText("chat")))
            return asyncRuns.snapshot(c, a, variant, input);
        if (ModelSpeechProvider.OPERATIONS.contains(input.path("operation").asText()))
            return speechSnapshot(c, a, variant, input);
        if (ModelStructuredProvider.OPERATIONS.contains(input.path("operation").asText()))
            return ModelStructuredProvider.snapshot(this, c, a, variant, input);
        if (!input.path("operation").asText("chat").equals("chat"))
            return ModelMediaProvider.snapshot(this, c, a, variant, input);
        String deploymentId = uuid(variant, "deploymentId");
        var model = resources.get(c, a, "deployment", deploymentId, null, false);
        if (!model.path("enabled").asBoolean()) throw fail(400, "MODEL_DISABLED");
        var config = model.path("config");
        String providerId = model.path("providerId").asText(),
                credentialId = model.path("credentialId").asText();
        var provider = resources.get(c, a, "provider", providerId, null, false);
        var cred = resources.get(c, a, "credential", credentialId, null, false);
        if (!cred.path("enabled").asBoolean()
                || cred.path("revoked").asBoolean()
                || !cred.path("providerId").asText().equals(providerId))
            throw fail(400, "CREDENTIAL_UNAVAILABLE");
        if (variant.has("parameters") && !ModelParameters.valid(variant.get("parameters")))
            throw fail(400, "INVALID_PARAMETERS");
        if (variant.has("parameterSettings"))
            resources.validate("parameter-settings", variant.get("parameterSettings"));
        var settings = object();
        JsonNode defaults = model.path("personalDefaults").path("chat");
        if (defaults.isObject())
            defaults.fields().forEachRemaining(e -> settings.set(e.getKey(), e.getValue()));
        if (variant.path("parameters").isObject())
            variant.path("parameters")
                    .fields()
                    .forEachRemaining(
                            e ->
                                    settings.set(
                                            e.getKey(),
                                            object().put("mode", "custom")
                                                    .set("value", e.getValue())));
        if (variant.path("parameterSettings").isObject())
            variant.path("parameterSettings")
                    .fields()
                    .forEachRemaining(
                            e -> {
                                if (!e.getValue().path("mode").asText().equals("inherit"))
                                    settings.set(e.getKey(), e.getValue());
                            });
        ObjectNode systemTemplate =
                variant.hasNonNull("systemPromptTemplate")
                        ? template(c, a, variant.get("systemPromptTemplate"), "system")
                        : null;
        if (systemTemplate != null)
            settings.set(
                    "system",
                    object().put("mode", "custom")
                            .set("value", systemTemplate.get("renderedPrompt")));
        var resolved =
                ModelParameters.resolve(ModelParameters.definitions(model, "chat"), settings);
        // Playground reports tools as unsupported until it can display tool requests without
        // executing them.
        if (resolved.parameters().has("tools"))
            throw fail(400, "PLAYGROUND_TOOL_EXECUTION_UNSUPPORTED");
        var endpoint =
                config.path("endpointConfig").path("chat").isObject()
                        ? (ObjectNode) config.path("endpointConfig").path("chat").deepCopy()
                        : object();
        String adapter = endpoint.path("adapter").asText(provider.path("protocol").asText());
        if (!Set.of("openai", "openai-responses", "anthropic").contains(adapter))
            throw fail(501, "MODEL_ADAPTER_NOT_MIGRATED");
        endpoint.put("adapter", adapter);
        String base =
                endpoint.path("addressMode").asText().equals("model-base")
                        ? endpoint.path("baseUrlOverride").asText()
                        : provider.path("baseUrl").asText();
        String suffix =
                adapter.equals("anthropic")
                        ? "/messages"
                        : adapter.equals("openai-responses") ? "/responses" : "/chat/completions";
        String url =
                endpoint.path("addressMode").asText().equals("full-url")
                        ? endpoint.path("requestUrl").asText()
                        : base.replaceAll("/$", "") + suffix;
        endpoint.put("requestUrl", url);
        if (!endpoint.has("timeoutMs")) endpoint.put("timeoutMs", 120000);
        var snap =
                object().put("operation", "chat")
                        .put("deploymentId", deploymentId)
                        .put("deploymentVersion", model.path("revision").asLong())
                        .put("providerId", providerId)
                        .put("providerVersion", provider.path("revision").asLong())
                        .put("credentialId", credentialId)
                        .put("credentialVersion", cred.path("revision").asLong())
                        .put("protocol", provider.path("protocol").asText())
                        .put("baseUrl", base)
                        .put("model", config.path("model").asText())
                        .put("input", input.path("input").asText())
                        .put("parameterDefinitionVersion", resolved.version());
        if (input.hasNonNull("promptTemplate")) {
            var rendered = template(c, a, input.get("promptTemplate"), "chat");
            if (!rendered.path("renderedPrompt").asText().equals(input.path("input").asText()))
                throw fail(400, "PROMPT_RENDER_MISMATCH");
            snap.setAll(rendered);
        }
        if (systemTemplate != null) snap.set("systemPromptTemplate", systemTemplate);
        snap.set("capabilities", config.path("capabilities"));
        snap.set("parameters", resolved.parameters());
        snap.set("omittedParameters", resolved.omitted());
        snap.set("parameterSettings", settings);
        snap.set("endpoint", endpoint);
        if (input.has("attachments")) snap.set("attachments", input.get("attachments"));
        else snap.putArray("attachments");
        var pins =
                modelAssets == null
                        ? ConfigurationStore.JSON.createArrayNode()
                        : modelAssets.pin(
                                c,
                                a,
                                input.path("attachments"),
                                input.hasNonNull("assetSessionId")
                                        ? input.path("assetSessionId").asText()
                                        : null);
        if (!pins.isEmpty() && !config.path("capabilities").path("vision").asBoolean())
            throw fail(400, "MODEL_VISION_UNSUPPORTED");
        snap.set("assetPins", pins);
        var messages = snap.putArray("messages");
        if (resolved.parameters().has("system"))
            messages.add(
                    object().put("role", "system")
                            .put("content", resolved.parameters().path("system").asText()));
        if (conversation != null)
            for (var past :
                    rows(
                            c,
                            "SELECT snapshot_json,output_text FROM studio_model_run_view WHERE"
                                + " conversation_id=? AND side=? AND status='succeeded' ORDER BY"
                                + " created_at,id",
                            conversation,
                            variant.path("side").asText())) {
                var previous = parse(text(past, "snapshot_json"));
                var user =
                        object().put("role", "user")
                                .put("content", previous.path("input").asText());
                if (previous.has("assetPins")) user.set("assetPins", previous.get("assetPins"));
                messages.add(user);
                messages.add(
                        object().put("role", "assistant")
                                .put("content", text(past, "output_text")));
            }
        if (messages.size() > 400) throw fail(400, "CONVERSATION_CONTEXT_LIMIT");
        var current = object().put("role", "user").put("content", input.path("input").asText());
        if (!pins.isEmpty()) current.set("assetPins", pins);
        messages.add(current);
        if (input.has("assetSessionId")) snap.set("assetSessionId", input.get("assetSessionId"));
        return snap;
    }

    JsonNode speechSnapshot(Connection c, Accounts.Actor actor, JsonNode variant, JsonNode input)
            throws Exception {
        String op = input.path("operation").asText();
        if (modelAssets == null || modelAssets.blobs == null)
            throw fail(503, "ASSET_STORE_UNAVAILABLE");
        if (op.equals("tts") && modelAssets.generated == null)
            throw fail(503, "GENERATED_ASSET_STORE_UNAVAILABLE");
        if (!input.path("mode").asText("conversation").equals("experiment")
                || input.hasNonNull("conversationId"))
            throw fail(400, "SPEECH_EXPERIMENT_REQUIRED");
        if (input.has("documents") || variant.hasNonNull("systemPromptTemplate"))
            throw fail(400, "SPEECH_INPUT_UNSUPPORTED");
        String session = ModelConversations.uuid(input, "assetSessionId");
        modelAssets.session(c, actor, session);
        String deployment = ModelConversations.uuid(variant, "deploymentId");
        var model = resources.get(c, actor, "deployment", deployment, null, false);
        if (!model.path("enabled").asBoolean()) throw fail(400, "MODEL_DISABLED");
        var config = model.path("config");
        String providerId = model.path("providerId").asText(),
                credentialId = model.path("credentialId").asText();
        var provider = resources.get(c, actor, "provider", providerId, null, false);
        var credential = resources.get(c, actor, "credential", credentialId, null, false);
        if (!credential.path("enabled").asBoolean()
                || credential.path("revoked").asBoolean()
                || !credential.path("providerId").asText().equals(providerId))
            throw fail(400, "CREDENTIAL_UNAVAILABLE");
        if (variant.has("parameters") && !ModelParameters.valid(variant.path("parameters")))
            throw fail(400, "INVALID_PARAMETERS");
        if (variant.has("parameterSettings"))
            resources.validate("parameter-settings", variant.get("parameterSettings"));
        var settings = ModelConversations.object();
        var defaults = model.at("/personalDefaults/" + op);
        if (defaults.isObject())
            defaults.fields().forEachRemaining(e -> settings.set(e.getKey(), e.getValue()));
        variant.path("parameters")
                .fields()
                .forEachRemaining(
                        e ->
                                settings.set(
                                        e.getKey(),
                                        ModelConversations.object()
                                                .put("mode", "custom")
                                                .set("value", e.getValue())));
        variant.path("parameterSettings")
                .fields()
                .forEachRemaining(
                        e -> {
                            if (!e.getValue().path("mode").asText().equals("inherit"))
                                settings.set(e.getKey(), e.getValue());
                        });
        var resolved = ModelParameters.resolve(ModelParameters.definitions(model, op), settings);
        var endpoint =
                config.path("endpointConfig").path(op).isObject()
                        ? (ObjectNode) config.path("endpointConfig").path(op).deepCopy()
                        : ModelConversations.object();
        String adapter = endpoint.path("adapter").asText(provider.path("protocol").asText());
        if (!adapter.equals("openai")) throw fail(501, "MODEL_SPEECH_ADAPTER_NOT_MIGRATED");
        endpoint.put("adapter", adapter);
        String base =
                endpoint.path("addressMode").asText().equals("model-base")
                        ? endpoint.path("baseUrlOverride").asText()
                        : provider.path("baseUrl").asText();
        String url =
                endpoint.path("addressMode").asText().equals("full-url")
                        ? endpoint.path("requestUrl").asText()
                        : base.replaceAll("/$", "")
                                + (op.equals("tts") ? "/audio/speech" : "/audio/transcriptions");
        endpoint.put("requestUrl", url);
        if (!endpoint.has("timeoutMs")) endpoint.put("timeoutMs", 120000);
        var pins = modelAssets.pin(c, actor, input.path("attachments"), session);
        if (op.equals("asr")
                && (pins.size() != 1 || !pins.get(0).path("mime").asText().startsWith("audio/")))
            throw fail(400, "ASR_SINGLE_AUDIO_REQUIRED");
        if (op.equals("tts") && !pins.isEmpty()) throw fail(400, "TTS_ATTACHMENTS_UNSUPPORTED");
        var out =
                ModelConversations.object()
                        .put("operation", op)
                        .put("deploymentId", deployment)
                        .put("deploymentVersion", model.path("revision").asLong())
                        .put("providerId", providerId)
                        .put("providerVersion", provider.path("revision").asLong())
                        .put("credentialId", credentialId)
                        .put("credentialVersion", credential.path("revision").asLong())
                        .put("protocol", provider.path("protocol").asText())
                        .put("baseUrl", base)
                        .put("model", config.path("model").asText())
                        .put("input", input.path("input").asText())
                        .put("assetSessionId", session)
                        .put("parameterDefinitionVersion", resolved.version());
        out.set("capabilities", config.path("capabilities"));
        out.set("parameters", resolved.parameters());
        out.set("parameterSettings", settings);
        out.set("omittedParameters", resolved.omitted());
        out.set("endpoint", endpoint);
        out.set(
                "attachments",
                input.has("attachments")
                        ? input.get("attachments")
                        : ConfigurationStore.JSON.createArrayNode());
        out.set("assetPins", pins);
        out.putArray("messages");
        if (input.hasNonNull("promptTemplate")) {
            var rendered = template(c, actor, input.get("promptTemplate"), op);
            if (!rendered.path("renderedPrompt").asText().equals(input.path("input").asText()))
                throw fail(400, "PROMPT_RENDER_MISMATCH");
            out.setAll(rendered);
        }
        ModelSpeechProvider.validate(out);
        return out;
    }

    ObjectNode template(Connection c, Accounts.Actor a, JsonNode use, String operation)
            throws Exception {
        fields(use, "templateId", "templateVersion", "variables");
        long version = use.path("templateVersion").asLong();
        if (version < 1) throw fail(400, "PROMPT_VERSION_REQUIRED");
        var prompt = resources.get(c, a, "prompt", uuid(use, "templateId"), version, false);
        boolean allowed = false;
        for (var op : prompt.path("supportedOperations"))
            if (op.asText().equals(operation)
                    || operation.equals("chat") && op.asText().equals("text")) allowed = true;
        if (!allowed) throw fail(400, "PROMPT_OPERATION_UNSUPPORTED");
        var supplied = use.path("variables");
        if (!supplied.isMissingNode() && !supplied.isObject())
            throw fail(400, "INVALID_PROMPT_VARIABLES");
        var values = object();
        for (var definition : prompt.path("variables")) {
            String key = definition.path("name").asText();
            JsonNode value =
                    supplied.has(key) ? supplied.get(key) : definition.path("defaultValue");
            if (!value.isTextual()
                    || value.asText().length() > 50000
                    || definition.path("required").asBoolean() && value.asText().isBlank())
                throw fail(400, "INVALID_PROMPT_VARIABLE");
            values.set(key, value);
        }
        supplied.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!values.has(k)) throw fail(400, "UNDEFINED_PROMPT_VARIABLE");
                        });
        var matcher =
                java.util.regex.Pattern.compile("\\{\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}\\}")
                        .matcher(prompt.path("content").asText());
        var result = new StringBuffer();
        while (matcher.find())
            matcher.appendReplacement(
                    result,
                    java.util.regex.Matcher.quoteReplacement(
                            values.path(matcher.group(1)).asText()));
        matcher.appendTail(result);
        if (result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 256000)
            throw fail(400, "PROMPT_RENDER_TOO_LARGE");
        var snapshot =
                object().put("promptTemplateId", use.path("templateId").asText())
                        .put("promptTemplateVersion", version)
                        .put("renderedPrompt", result.toString());
        snapshot.set("promptTemplateVariables", values);
        return snapshot;
    }

    void execute(Accounts.Actor a, String id, String expectedAttempt) {
        var buffer = new StringBuilder();
        var usage = object();
        try {
            var snap =
                    db.tx(
                            c -> {
                                var r = row(c, a, id, true);
                                if (!text(r, "status").equals("queued")
                                        || !text(r, "owner_epoch").equals(epoch)
                                        || !text(r, "attempt_id").equals(expectedAttempt))
                                    return null;
                                var s = parse(text(r, "snapshot_json"));
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET"
                                                + " status='submitting',request_json=? WHERE id=?",
                                        io.agentstudio.platform.persistence.Jdbc.document(
                                                c,
                                                json(
                                                        ModelAssets.evidence(
                                                                ModelAsyncRuns.isSnapshot(s)
                                                                        ? ModelAsyncRuns.request(s)
                                                                        : ModelMediaProvider
                                                                                        .OPERATIONS
                                                                                        .contains(
                                                                                                s.path(
                                                                                                                "operation")
                                                                                                        .asText())
                                                                                ? ModelMediaProvider
                                                                                        .request(s)
                                                                                : ModelStructuredProvider
                                                                                                .OPERATIONS
                                                                                                .contains(
                                                                                                        s.path(
                                                                                                                        "operation")
                                                                                                                .asText())
                                                                                        ? ModelStructuredProvider
                                                                                                .request(
                                                                                                        s)
                                                                                        : ModelSpeechProvider
                                                                                                        .OPERATIONS
                                                                                                        .contains(
                                                                                                                s.path(
                                                                                                                                "operation")
                                                                                                                        .asText())
                                                                                                ? ModelSpeechProvider
                                                                                                        .request(
                                                                                                                s)
                                                                                                : ModelProvider
                                                                                                        .request(
                                                                                                                s)))),
                                        id);
                                event(c, id, text(r, "attempt_id"), "submitting", object());
                                return s;
                            });
            if (snap == null) return;
            notifyChange(id);
            String secret =
                    db.tx(
                            c -> {
                                resources.writeContext(c, a);
                                var latest =
                                        resources.get(
                                                c,
                                                a,
                                                "credential",
                                                snap.path("credentialId").asText(),
                                                null,
                                                false);
                                if (!latest.path("enabled").asBoolean()
                                        || latest.path("revoked").asBoolean())
                                    throw fail(403, "CREDENTIAL_UNAVAILABLE");
                                var frozen =
                                        resources.get(
                                                c,
                                                a,
                                                "credential",
                                                snap.path("credentialId").asText(),
                                                snap.path("credentialVersion").asLong(),
                                                false);
                                return resources.modelSecret(a, frozen, snap.path("providerId").asText());
                            });
            if (ModelAsyncRuns.isSnapshot(snap)) {
                asyncRuns.submit(a, id, expectedAttempt, snap, secret);
                return;
            }
            if (ModelMediaProvider.OPERATIONS.contains(snap.path("operation").asText())) {
                executeMedia(a, id, expectedAttempt, snap, secret);
                return;
            }
            if (ModelStructuredProvider.OPERATIONS.contains(snap.path("operation").asText())) {
                executeStructured(a, id, expectedAttempt, snap, secret);
                return;
            }
            if (ModelSpeechProvider.OPERATIONS.contains(snap.path("operation").asText())) {
                executeSpeech(a, id, expectedAttempt, snap, secret);
                return;
            }
            JsonNode wire = modelAssets == null ? snap : modelAssets.hydrate(a, snap);
            db.tx(
                    c -> {
                        var current = row(c, a, id, true);
                        if (text(current, "attempt_id").equals(expectedAttempt)
                                && text(current, "owner_epoch").equals(epoch)
                                && ACTIVE.contains(text(current, "status")))
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET request_json=? WHERE id=?",
                                    io.agentstudio.platform.persistence.Jdbc.document(c,json(ModelAssets.evidence(ModelProvider.request(wire)))),
                                    id);
                        return null;
                    });
            final long[] last = {System.nanoTime()};
            ModelProvider.execute(
                    resources,
                    wire,
                    secret,
                    new ModelProvider.Sink() {
                        public void call(Call call) {
                            calls.put(expectedAttempt, call);
                            try {
                                var current = get(a, id);
                                if (!ACTIVE.contains(current.path("status").asText())
                                        || !current.path("attemptId")
                                                .asText()
                                                .equals(expectedAttempt)) call.cancel();
                            } catch (Exception e) {
                                call.cancel();
                            }
                        }

                        public void delta(String text) throws Exception {
                            buffer.append(text);
                            if (buffer.length() > 2_000_000) throw fail(502, "MODEL_OUTPUT_LIMIT");
                            if (System.nanoTime() - last[0] > 150_000_000L) {
                                progress(a, id, expectedAttempt, buffer.toString());
                                last[0] = System.nanoTime();
                            }
                        }

                        public void usage(JsonNode value) {
                            if (value.isObject())
                                value.fields()
                                        .forEachRemaining(e -> usage.set(e.getKey(), e.getValue()));
                        }
                    });
            progress(a, id, expectedAttempt, buffer.toString());
            finish(
                    a,
                    id,
                    expectedAttempt,
                    "succeeded",
                    null,
                    buffer.toString(),
                    usage.isEmpty() ? null : usage);
        } catch (ConfigurationStore.Failure e) {
            try {
                progress(a, id, expectedAttempt, buffer.toString());
                finish(
                        a,
                        id,
                        expectedAttempt,
                        "failed",
                        e.getMessage(),
                        null,
                        usage.isEmpty() ? null : usage);
            } catch (Exception persistence) {
                diagnostic(id, persistence);
            }
        } catch (Exception e) {
            try {
                progress(a, id, expectedAttempt, buffer.toString());
                String unknownCode =
                        db.read(
                                c ->
                                        ModelStructuredProvider.OPERATIONS.contains(
                                                        parse(
                                                                        text(
                                                                                row(
                                                                                        c, a, id,
                                                                                        false),
                                                                                "snapshot_json"))
                                                                .path("operation")
                                                                .asText())
                                                ? "MODEL_STRUCTURED_RESULT_UNKNOWN"
                                                : "MODEL_STREAM_INTERRUPTED");
                finish(
                        a,
                        id,
                        expectedAttempt,
                        "submitting_unknown",
                        unknownCode,
                        null,
                        usage.isEmpty() ? null : usage);
            } catch (Exception persistence) {
                diagnostic(id, persistence);
            }
        } finally {
            calls.remove(expectedAttempt);
            notifyChange(id);
        }
    }

    void executeSpeech(Accounts.Actor a, String id, String attempt, JsonNode snap, String secret) {
        boolean confirmed = false;
        try {
            try (var result =
                    ModelSpeechProvider.executeFile(
                            resources,
                            snap,
                            secret,
                            pin -> modelAssets.openPinFile(a, pin),
                            call -> {
                                calls.put(attempt, call);
                                try {
                                    var current = get(a, id);
                                    if (!ACTIVE.contains(current.path("status").asText())
                                            || !current.path("attemptId").asText().equals(attempt))
                                        call.cancel();
                                } catch (Exception e) {
                                    call.cancel();
                                }
                            },
                            modelAssets.maxBytes)) {
                confirmed = true;
                if (snap.path("operation").asText().equals("asr")) {
                    db.tx(
                            c -> {
                                var current = row(c, a, id, true);
                                if (!text(current, "attempt_id").equals(attempt)
                                        || !text(current, "owner_epoch").equals(epoch)
                                        || !ACTIVE.contains(text(current, "status"))) return null;
                                var rawUsage = result.usage() == null ? object() : result.usage();
                                var seconds =
                                        rawUsage.has("audio_seconds")
                                                ? rawUsage.path("audio_seconds")
                                                : rawUsage.has("seconds")
                                                        ? rawUsage.path("seconds")
                                                        : rawUsage.has("duration")
                                                                ? rawUsage.path("duration")
                                                                : result.evidence()
                                                                        .path("duration");
                                var measured =
                                        result.usage() == null && seconds.isMissingNode()
                                                ? null
                                                : (ObjectNode) usage(rawUsage);
                                if (measured != null && (seconds.isNumber() || seconds.isTextual()))
                                    measured.put("audioSeconds", seconds.asText());
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET"
                                            + " status='succeeded',output_text=?,result_json=?,usage_json=?,ended_at=?"
                                            + " WHERE id=?",
                                        result.text(),
                                        io.agentstudio.platform.persistence.Jdbc.document(
                                                c, json(result.evidence())),
                                        io.agentstudio.platform.persistence.Jdbc.document(
                                                c, measured == null ? null : json(measured)),
                                        System.currentTimeMillis(),
                                        id);
                                if (!result.text().isEmpty())
                                    event(
                                            c,
                                            id,
                                            attempt,
                                            "output",
                                            object().put("text", result.text()).put("offset", 0));
                                event(
                                        c,
                                        id,
                                        attempt,
                                        "result.updated",
                                        object().put("operation", "asr").put("resultStored", true));
                                event(
                                        c,
                                        id,
                                        attempt,
                                        "succeeded",
                                        object().put("status", "succeeded"));
                                return null;
                            });
                    return;
                }
                var receipt = modelAssets.generated.stageSpeech(this, a, id, attempt, snap, result);
                if (receipt == null) return;
                notifyChange(id);
                for (var artifact : receipt.path("artifacts")) {
                    try {
                        modelAssets.generated.retry(a, artifact.path("id").asText());
                    } catch (Exception archiveFailure) {
                        /* Keep confirmed audio, retry storage only. */
                    }
                }
                db.tx(
                        c -> {
                            var current = row(c, a, id, true);
                            if (!text(current, "attempt_id").equals(attempt)
                                    || !text(current, "owner_epoch").equals(epoch)
                                    || !ACTIVE.contains(text(current, "status"))) return null;
                            var saved = (ObjectNode) parse(text(current, "result_json"));
                            var artifacts = modelAssets.generated.views(c, a, id, attempt, saved);
                            boolean ready = !artifacts.isEmpty();
                            for (var artifact : artifacts) {
                                ready &= artifact.path("status").asText().equals("ready");
                                event(c, id, attempt, "artifact.created", artifact);
                            }
                            saved.set("artifacts", artifacts);
                            saved.put("assetStatus", ready ? "ready" : "archive_failed");
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET"
                                        + " status='succeeded',error_code=?,result_json=?,ended_at=?"
                                        + " WHERE id=?",
                                    ready ? null : "AUDIO_ARCHIVE_FAILED",
                                    io.agentstudio.platform.persistence.Jdbc.document(
                                            c, json(saved)),
                                    System.currentTimeMillis(),
                                    id);
                            event(
                                    c,
                                    id,
                                    attempt,
                                    "result.updated",
                                    object().put("operation", "tts").put("resultStored", true));
                            event(c, id, attempt, "succeeded", object().put("status", "succeeded"));
                            return null;
                        });
            }
        } catch (Exception e) {
            try {
                if (confirmed && repairConfirmedGeneration(a, id, attempt)) return;
                String code =
                        confirmed
                                ? "SPEECH_RESULT_PERSISTENCE_UNKNOWN"
                                : e instanceof ConfigurationStore.Failure
                                        ? e.getMessage()
                                        : "MODEL_SPEECH_RESULT_UNKNOWN";
                finish(
                        a,
                        id,
                        attempt,
                        confirmed || !(e instanceof ConfigurationStore.Failure)
                                ? "submitting_unknown"
                                : "failed",
                        code,
                        null,
                        null);
            } catch (Exception persistence) {
                diagnostic(id, persistence);
            }
        } finally {
            calls.remove(attempt);
            notifyChange(id);
        }
    }

    void executeStructured(
            Accounts.Actor a, String id, String attempt, JsonNode snap, String secret)
            throws Exception {
        var result =
                ModelStructuredProvider.execute(
                        resources,
                        snap,
                        secret,
                        new ModelProvider.Sink() {
                            public void call(Call call) {
                                calls.put(attempt, call);
                                try {
                                    var current = get(a, id);
                                    if (!ACTIVE.contains(current.path("status").asText())
                                            || !current.path("attemptId").asText().equals(attempt))
                                        call.cancel();
                                } catch (Exception e) {
                                    call.cancel();
                                }
                            }

                            public void delta(String text) {
                                throw new IllegalStateException(
                                        "Structured operation cannot emit chat deltas");
                            }

                            public void usage(JsonNode ignored) {}
                        });
        db.tx(
                c -> {
                    var current = row(c, a, id, true);
                    if (!text(current, "attempt_id").equals(attempt)
                            || !text(current, "owner_epoch").equals(epoch)
                            || !ACTIVE.contains(text(current, "status"))) return null;
                    update(
                            c,
                            "UPDATE studio_model_run_view SET"
                                + " status='succeeded',result_json=?,usage_json=?,ended_at=? WHERE"
                                + " id=?",
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(result.result())),
                            io.agentstudio.platform.persistence.Jdbc.document(c,result.usage() == null ? null : json(usage(result.usage()))),
                            System.currentTimeMillis(),
                            id);
                    event(
                            c,
                            id,
                            attempt,
                            "result.updated",
                            object().put("operation", snap.path("operation").asText())
                                    .put("resultStored", true));
                    event(c, id, attempt, "succeeded", object().put("status", "succeeded"));
                    return null;
                });
        notifyChange(id);
    }

    /**
     * Synchronous generation followed by independently retryable archival, fenced to this attempt.
     */
    void executeMedia(Accounts.Actor a, String id, String attempt, JsonNode snap, String secret) {
        boolean confirmed = false;
        try {
            if (modelAssets == null || modelAssets.generated == null)
                throw fail(503, "GENERATED_ASSET_STORE_UNAVAILABLE");
            var result =
                    ModelMediaProvider.execute(
                            resources,
                            modelAssets,
                            a,
                            snap,
                            secret,
                            call -> {
                                calls.put(attempt, call);
                                try {
                                    var current = get(a, id);
                                    if (!ACTIVE.contains(current.path("status").asText())
                                            || !current.path("attemptId").asText().equals(attempt))
                                        call.cancel();
                                } catch (Exception e) {
                                    call.cancel();
                                }
                            });
            confirmed = true;
            var receipt = modelAssets.generated.stage(this, a, id, attempt, snap, result);
            if (receipt == null) return;
            notifyChange(id);
            for (var artifact : receipt.path("artifacts")) {
                try {
                    modelAssets.generated.retry(a, artifact.path("id").asText());
                } catch (Exception archiveFailure) {
                    /* Receipt stays recoverable; never reissue generation. */
                }
            }
            db.tx(
                    c -> {
                        var current = row(c, a, id, true);
                        if (!text(current, "attempt_id").equals(attempt)
                                || !text(current, "owner_epoch").equals(epoch)
                                || !ACTIVE.contains(text(current, "status"))) return null;
                        var saved = (ObjectNode) parse(text(current, "result_json"));
                        var images = modelAssets.generated.views(c, a, id, attempt, saved);
                        boolean ready = !images.isEmpty();
                        for (var image : images) {
                            ready &= image.path("status").asText().equals("ready");
                            event(c, id, attempt, "artifact.created", image);
                        }
                        saved.set("artifacts", images);
                        saved.put("assetStatus", ready ? "ready" : "archive_failed");
                        update(
                                c,
                                "UPDATE studio_model_run_view SET"
                                    + " status='succeeded',error_code=?,result_json=?,ended_at=?"
                                    + " WHERE id=?",
                                ready ? null : "IMAGE_ARCHIVE_FAILED",
                                io.agentstudio.platform.persistence.Jdbc.document(c,json(saved)),
                                System.currentTimeMillis(),
                                id);
                        event(c, id, attempt, "result.updated", saved);
                        event(c, id, attempt, "succeeded", object().put("status", "succeeded"));
                        return null;
                    });
        } catch (Exception e) {
            try {
                if (confirmed && repairConfirmedGeneration(a, id, attempt)) return;
                String code =
                        confirmed
                                ? "IMAGE_RESULT_PERSISTENCE_UNKNOWN"
                                : e instanceof ConfigurationStore.Failure
                                        ? e.getMessage()
                                        : "MODEL_IMAGE_RESULT_UNKNOWN";
                finish(
                        a,
                        id,
                        attempt,
                        confirmed || !(e instanceof ConfigurationStore.Failure)
                                ? "submitting_unknown"
                                : "failed",
                        code,
                        null,
                        null);
            } catch (Exception persistence) {
                diagnostic(id, persistence);
            }
        } finally {
            calls.remove(attempt);
            notifyChange(id);
        }
    }

    /**
     * Recover a committed generation receipt without replaying the provider or erasing recorded
     * usage.
     */
    boolean repairConfirmedGeneration(Accounts.Actor a, String id, String attempt)
            throws Exception {
        return db.tx(
                c -> {
                    var current = row(c, a, id, true);
                    if (!text(current, "attempt_id").equals(attempt)
                            || !text(current, "owner_epoch").equals(epoch)
                            || !ACTIVE.contains(text(current, "status"))) return true;
                    var receipt = parse(text(current, "result_json"));
                    if (!receipt.path("generationStatus").asText().equals("succeeded")
                            || !receipt.path("artifacts").isArray()
                            || receipt.path("artifacts").isEmpty()) return false;
                    var actual = modelAssets.generated.views(c, a, id, attempt, receipt);
                    boolean ready = actual.size() == receipt.path("artifacts").size();
                    for (var item : actual) ready &= item.path("status").asText().equals("ready");
                    var result = (ObjectNode) receipt.deepCopy();
                    if (actual.size() == receipt.path("artifacts").size())
                        result.set("artifacts", actual);
                    result.put("assetStatus", ready ? "ready" : "archive_failed");
                    String error = archiveError(parse(text(current, "snapshot_json")));
                    update(
                            c,
                            "UPDATE studio_model_run_view SET"
                                + " status='succeeded',error_code=?,result_json=?,ended_at=? WHERE"
                                + " id=?",
                            ready ? null : error,
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                            System.currentTimeMillis(),
                            id);
                    event(
                            c,
                            id,
                            attempt,
                            "succeeded",
                            object().put("status", "succeeded")
                                    .put("reason", "CONFIRMED_GENERATION_FINALIZED"));
                    return true;
                });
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

    void progress(Accounts.Actor a, String id, String expectedAttempt, String output)
            throws Exception {
        db.tx(
                c -> {
                    var r = row(c, a, id, true);
                    if (ACTIVE.contains(text(r, "status"))
                            && text(r, "owner_epoch").equals(epoch)
                            && text(r, "attempt_id").equals(expectedAttempt)) {
                        update(
                                c,
                                "UPDATE studio_model_run_view SET status='running',output_text=?"
                                        + " WHERE id=?",
                                output,
                                id);
                        String previous = text(r, "output_text");
                        if (output.length() > previous.length())
                            event(
                                    c,
                                    id,
                                    text(r, "attempt_id"),
                                    "output",
                                    object().put("text", output.substring(previous.length()))
                                            .put("offset", previous.length()));
                    }
                    return null;
                });
        notifyChange(id);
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
        db.tx(
                c -> {
                    var r = row(c, a, id, true);
                    if (ACTIVE.contains(text(r, "status"))
                            && text(r, "owner_epoch").equals(epoch)
                            && text(r, "attempt_id").equals(expectedAttempt)) {
                        update(
                                c,
                                "UPDATE studio_model_run_view SET"
                                    + " status=?,error_code=?,ended_at=?,output_text=?,usage_json=?"
                                    + " WHERE id=?",
                                status,
                                error,
                                System.currentTimeMillis(),
                                output == null ? text(r, "output_text") : output,
                                io.agentstudio.platform.persistence.Jdbc.document(c,usage == null ? null : json(usage(usage))),
                                id);
                        event(c, id, text(r, "attempt_id"), status, object().put("status", status));
                    }
                    return null;
                });
        notifyChange(id);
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
                                    io.agentstudio.platform.persistence.Jdbc.document(
                                            c, json(prior)),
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
                                        "id",
                                        text(r, "id"),
                                        "title",
                                        text(r, "title"),
                                        "createdAt",
                                        date(number(r, "created_at"))));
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
                                    "id",
                                    id,
                                    "title",
                                    text(conv, "title"),
                                    "createdAt",
                                    date(number(conv, "created_at"))),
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
                            io.agentstudio.platform.persistence.Jdbc.document(
                                    c, json(input.path("snapshot"))),
                            io.agentstudio.platform.persistence.Jdbc.document(c, json(frozen)),
                            System.currentTimeMillis());
                    return Map.of("id", id);
                });
    }

    /** Single platform process startup fence: previous in-flight requests are never replayed. */
    public void recover() throws Exception {
        asyncRuns.recover();
        String cursor = "";
        while (!closed) {
            final String after = cursor;
            var page =
                    db.read(
                            c ->
                                    rows(
                                            c,
                                            "SELECT id FROM studio_model_run_view WHERE id>? AND"
                                                + " (status IN"
                                                + " ('queued','submitting','running','cancel_requested')"
                                                + " OR (status='submitting_unknown' AND result_json"
                                                + " IS NOT NULL)) AND owner_epoch<>? ORDER BY id"
                                                + " LIMIT 64",
                                            after,
                                            epoch));
            if (page.isEmpty()) break;
            db.tx(
                    c -> {
                        for (var item : page) {
                            var r =
                                    one(
                                            c,
                                            "SELECT"
                                                + " id,attempt_id,status,snapshot_json,result_json,owner_epoch"
                                                + " FROM studio_model_run_view WHERE id=? FOR UPDATE",
                                            text(item, "id"));
                            if (r == null
                                    || text(r, "owner_epoch").equals(epoch)
                                    || !Set.of(
                                                    "queued",
                                                    "submitting",
                                                    "running",
                                                    "cancel_requested",
                                                    "submitting_unknown")
                                            .contains(text(r, "status"))) continue;
                            String id = text(r, "id");
                            boolean generated =
                                    (ModelMediaProvider.OPERATIONS.contains(
                                                            parse(text(r, "snapshot_json"))
                                                                    .path("operation")
                                                                    .asText())
                                                    || Set.of("tts", "video")
                                                            .contains(
                                                                    parse(text(r, "snapshot_json"))
                                                                            .path("operation")
                                                                            .asText()))
                                            && parse(text(r, "result_json"))
                                                    .path("generationStatus")
                                                    .asText()
                                                    .equals("succeeded");
                            if (text(r, "status").equals("submitting_unknown") && !generated)
                                continue;
                            String status = generated ? "succeeded" : "submitting_unknown",
                                    error =
                                            generated
                                                    ? archiveError(parse(text(r, "snapshot_json")))
                                                    : "PLATFORM_RESTARTED";
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET"
                                        + " owner_epoch=?,status=?,error_code=?,ended_at=? WHERE"
                                        + " id=?",
                                    epoch,
                                    status,
                                    error,
                                    System.currentTimeMillis(),
                                    id);
                            event(
                                    c,
                                    id,
                                    text(r, "attempt_id"),
                                    status,
                                    object().put(
                                                    "reason",
                                                    generated
                                                            ? "CONFIRMED_GENERATION_RECOVERED"
                                                            : "PLATFORM_RESTARTED")
                                            .put("archiveRetryRequired", generated));
                        }
                        return null;
                    });
            cursor = text(page.get(page.size() - 1), "id");
        }
    }

    public void close() {
        closed = true;
        asyncRuns.close();
        calls.values().forEach(Call::cancel);
        StudioExecutors.stop(executor);
        signals.keySet().forEach(this::notifyChange);
    }
}
