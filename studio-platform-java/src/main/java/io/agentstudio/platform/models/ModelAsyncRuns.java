package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.concurrent.StudioExecutors.Lane;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import okhttp3.Call;

import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;

/**
 * Owns only ordinary model async jobs. No provider submission or cancellation is transparently
 * retried.
 */
final class ModelAsyncRuns implements AutoCloseable {
    final ModelConversations models;
    final Resources resources;
    final Jdbc db;
    final ScheduledThreadPoolExecutor scheduler;
    final ConcurrentMap<String, Task> tasks = new ConcurrentHashMap<>();
    final ConcurrentMap<String, Call> transports = new ConcurrentHashMap<>();
    final long intervalMs, windowMs;
    volatile boolean closed;
    final int maxTasks;
    static final int MAX_POLLS = 20000;

    static final class Task {
        final Accounts.Actor actor;
        final String run, attempt;
        ScheduledFuture<?> future;
        boolean running, wake;
        int failures;

        Task(Accounts.Actor a, String r, String t) {
            actor = a;
            run = r;
            attempt = t;
        }
    }

    ModelAsyncRuns(ModelConversations models) {
        this(models, 5000, 86400000);
    }

    ModelAsyncRuns(ModelConversations models, long intervalMs, long windowMs) {
        this(models, intervalMs, windowMs, StudioExecutors.defaults());
    }

    ModelAsyncRuns(ModelConversations models, long intervalMs, long windowMs, StudioExecutors pools) {
        this.models = models;
        resources = models.resources;
        db = models.db;
        this.intervalMs = Math.max(20, intervalMs);
        this.windowMs = Math.max(200, windowMs);
        scheduler = pools.scheduler(Lane.MODEL_POLL);
        maxTasks = pools.pollLimit();
    }

    static boolean isSnapshot(JsonNode snapshot) {
        String adapter = snapshot.at("/endpoint/adapter").asText(),
                operation = snapshot.path("operation").asText();
        return operation.equals("video") && Set.of("openai", "dashscope-video").contains(adapter)
                || Set.of("image", "image-edit").contains(operation)
                        && adapter.equals("dashscope-image");
    }

    static boolean selects(
            Resources resources, Connection c, Accounts.Actor a, JsonNode variant, String operation)
            throws Exception {
        return operation.equals("video")
                || Set.of("image", "image-edit").contains(operation)
                        && resources
                                .get(
                                        c,
                                        a,
                                        "deployment",
                                        ModelConversations.uuid(variant, "deploymentId"),
                                        null,
                                        false)
                                .at("/config/endpointConfig/" + operation + "/adapter")
                                .asText()
                                .equals("dashscope-image");
    }

    static ObjectNode state(JsonNode result) {
        return result.path("async").isObject()
                ? (ObjectNode) result.path("async").deepCopy()
                : ModelConversations.object();
    }

    static ObjectNode result(Map<String, Object> row) throws Exception {
        var parsed = ModelPollProgress.result(row);
        return parsed.isObject() ? (ObjectNode) parsed.deepCopy() : ModelConversations.object();
    }

    static String job(JsonNode result) {
        return result.at("/async/jobId").asText("");
    }

    boolean owns(Map<String, Object> row, String attempt) {
        return text(row, "attempt_id").equals(attempt)
                && text(row, "owner_epoch").equals(models.epoch)
                && ModelConversations.ACTIVE.contains(text(row, "status"));
    }

    static ObjectNode request(JsonNode snapshot) {
        var body = ModelConversations.object().put("model", snapshot.path("model").asText());
        String adapter = snapshot.at("/endpoint/adapter").asText();
        if (adapter.equals("openai")) {
            body.put("prompt", snapshot.path("input").asText());
            snapshot.path("parameters")
                    .fields()
                    .forEachRemaining(e -> body.set(e.getKey(), e.getValue()));
            if (!snapshot.path("assetPins").isEmpty())
                body.set("input_reference", snapshot.path("assetPins"));
        } else {
            body.set("parameters", snapshot.path("parameters"));
            var input = body.putObject("input");
            if (adapter.equals("dashscope-image")) {
                var content =
                        input.putArray("messages")
                                .addObject()
                                .put("role", "user")
                                .putArray("content");
                for (var pin : snapshot.path("assetPins"))
                    content.addObject().set("imageAsset", pin);
                content.addObject().put("text", snapshot.path("input").asText());
            } else {
                input.put("prompt", snapshot.path("input").asText());
                if (!snapshot.path("assetPins").isEmpty())
                    input.set("referenceAsset", snapshot.path("assetPins").get(0));
            }
        }
        return body;
    }

    JsonNode snapshot(Connection c, Accounts.Actor actor, JsonNode variant, JsonNode input)
            throws Exception {
        String op = input.path("operation").asText();
        if (!input.path("mode").asText().equals("experiment") || input.hasNonNull("conversationId"))
            throw fail(400, "ASYNC_EXPERIMENT_REQUIRED");
        if (input.has("documents") || variant.hasNonNull("systemPromptTemplate"))
            throw fail(400, "ASYNC_INPUT_UNSUPPORTED");
        if (models.getModelAssets() == null
                || models.getModelAssets().generated == null
                || models.getModelAssets().blobs == null)
            throw fail(503, "GENERATED_ASSET_STORE_UNAVAILABLE");
        String session = ModelConversations.uuid(input, "assetSessionId");
        models.getModelAssets().session(c, actor, session);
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
        if (!(op.equals("video") && Set.of("openai", "dashscope-video").contains(adapter)
                || Set.of("image", "image-edit").contains(op) && adapter.equals("dashscope-image")))
            throw fail(501, "MODEL_ASYNC_ADAPTER_UNSUPPORTED");
        endpoint.put("adapter", adapter);
        String base =
                endpoint.path("addressMode").asText().equals("model-base")
                        ? endpoint.path("baseUrlOverride").asText()
                        : provider.path("baseUrl").asText();
        String path =
                adapter.equals("openai")
                        ? "/videos"
                        : adapter.equals("dashscope-image")
                                ? "/api/v1/services/aigc/image-generation/generation"
                                : "/api/v1/services/aigc/video-generation/video-synthesis";
        String url =
                endpoint.path("addressMode").asText().equals("full-url")
                        ? endpoint.path("requestUrl").asText()
                        : base.replaceAll("/$", "") + path;
        endpoint.put("requestUrl", url);
        if (!endpoint.has("timeoutMs")) endpoint.put("timeoutMs", 120000);
        if (endpoint.path("addressMode").asText().equals("full-url")
                && endpoint.path("statusUrlTemplate").asText().isBlank())
            throw fail(400, "MODEL_STATUS_ENDPOINT_REQUIRED");
        for (String field : List.of("statusUrlTemplate", "cancelUrlTemplate")) {
            String template = endpoint.path(field).asText();
            if (!template.isBlank()
                    && (template.indexOf("{taskId}") < 0
                            || template.indexOf("{taskId}") != template.lastIndexOf("{taskId}")
                            || template.replace("{taskId}", "").matches(".*[{}].*")))
                throw fail(400, "INVALID_TASK_URL_TEMPLATE");
        }
        var pins = models.getModelAssets().pin(c, actor, input.path("attachments"), session);
        for (var pin : pins)
            if (!Set.of("image/png", "image/jpeg").contains(pin.path("mime").asText()))
                throw fail(400, "IMAGE_INPUT_REQUIRED");
        if (op.equals("image-edit") && pins.isEmpty()) throw fail(400, "IMAGE_INPUT_REQUIRED");
        if (op.equals("video") && pins.size() > 1) throw fail(400, "VIDEO_REFERENCE_LIMIT");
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
        out.set("assetPins", pins);
        out.set(
                "attachments",
                input.path("attachments").isArray()
                        ? input.path("attachments")
                        : ConfigurationStore.JSON.createArrayNode());
        out.putArray("messages");
        if (input.hasNonNull("promptTemplate")) {
            var rendered = models.template(c, actor, input.get("promptTemplate"), op);
            if (!rendered.path("renderedPrompt").asText().equals(input.path("input").asText()))
                throw fail(400, "PROMPT_RENDER_MISMATCH");
            out.setAll(rendered);
        }
        return out;
    }

    void submit(
            Accounts.Actor actor, String run, String attempt, JsonNode snapshot, String secret) {
        try {
            var submitted =
                    ModelAsyncMediaProvider.submitFile(
                            resources,
                            snapshot,
                            secret,
                            pin -> models.getModelAssets().openPinFile(actor, pin),
                            call -> transport(run, "submit", call));
            boolean accepted =
                    db.tx(
                            c -> {
                                var row = models.row(c, actor, run, true);
                                if (!owns(row, attempt)) return false;
                                var result = result(row);
                                var async = state(result);
                                if (async.hasNonNull("jobId")
                                        && !async.path("jobId").asText().equals(submitted.jobId()))
                                    throw fail(409, "PROVIDER_JOB_CONFLICT");
                                long now = System.currentTimeMillis();
                                async.put("jobId", submitted.jobId())
                                        .put("submittedAt", now)
                                        .put("deadlineAt", now + windowMs)
                                        .put("pollCount", 0)
                                        .put("lastState", "submitted");
                                if (submitted.requestId() != null)
                                    async.put("requestId", submitted.requestId());
                                ModelPollProgress.save(c, row, async);
                                result.set("async", async);
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET"
                                            + " status=?,result_json=?,usage_json=?,error_code=NULL"
                                            + " WHERE id=?",
                                        async.has("cancelIntentAt")
                                                ? "cancel_requested"
                                                : "running",
                                        io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                                        io.agentstudio.platform.persistence.Jdbc.document(c,submitted.usage() == null
                                                ? null
                                                : json(ModelConversations.usage(submitted.usage()))),
                                        run);
                                models.event(
                                        c,
                                        run,
                                        attempt,
                                        "submitted",
                                        ModelConversations.object()
                                                .put("providerJobId", submitted.jobId()));
                                return true;
                            });
            if (accepted) schedule(actor, run, attempt, intervalMs);
        } catch (Exception e) {
            try {
                boolean knownRejection =
                        e instanceof ConfigurationStore.Failure
                                && !e.getMessage().matches("MODEL_HTTP_(5[0-9]{2}|408)");
                var persisted = db.read(c -> result(models.row(c, actor, run, false)));
                if (!job(persisted).isBlank()) {
                    unknown(actor, run, attempt, "MODEL_ASYNC_TRACKING_UNKNOWN");
                    return;
                }
                models.finish(
                        actor,
                        run,
                        attempt,
                        knownRejection ? "failed" : "submitting_unknown",
                        knownRejection ? e.getMessage() : "MODEL_ASYNC_SUBMISSION_UNKNOWN",
                        null,
                        null);
            } catch (Exception persistence) {
                ModelConversations.diagnostic(run, persistence);
            }
        } finally {
            transports.remove(run + ":submit");
            models.notifyChange(run);
        }
    }

    void transport(String run, String phase, Call call) {
        transports.put(run + ":" + phase, call);
        if (closed) call.cancel();
    }

    String credential(Accounts.Actor actor, JsonNode snap) throws Exception {
        return db.read(
                c -> {
                    if (one(
                                    c,
                                    Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                                    actor.userId(),
                                    actor.spaceId(),
                                    actor.tenantId())
                            == null) throw fail(403, "MEMBERSHIP_REVOKED");
                    var latest =
                            resources.get(
                                    c,
                                    actor,
                                    "credential",
                                    snap.path("credentialId").asText(),
                                    null,
                                    false);
                    if (!latest.path("enabled").asBoolean() || latest.path("revoked").asBoolean())
                        throw fail(403, "CREDENTIAL_UNAVAILABLE");
                    var fixed =
                            resources.get(
                                    c,
                                    actor,
                                    "credential",
                                    snap.path("credentialId").asText(),
                                    snap.path("credentialVersion").asLong(),
                                    false);
                    return resources.modelSecret(actor, fixed, snap.path("providerId").asText());
                });
    }

    synchronized void schedule(Accounts.Actor a, String run, String attempt, long delay)
            throws Exception {
        if (closed) return;
        Task task = tasks.get(run);
        if (task == null) {
            if (tasks.size() >= maxTasks) {
                unknown(a, run, attempt, "ASYNC_TRACKING_CAPACITY");
                return;
            }
            var candidate = new Task(a, run, attempt);
            var previous = tasks.putIfAbsent(run, candidate);
            task = previous == null ? candidate : previous;
        }
        if (!task.attempt.equals(attempt)) {
            if (task.future != null) task.future.cancel(false);
            task = new Task(a, run, attempt);
            tasks.put(run, task);
        }
        synchronized (task) {
            if (task.running) {
                task.wake = true;
                return;
            }
            if (task.future != null && !task.future.isDone()) task.future.cancel(false);
            enqueue(task, delay);
        }
    }

    private void enqueue(Task task, long delay) {
        try {
            task.future = scheduler.schedule(() -> tick(task), delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException unavailable) {
            tasks.remove(task.run, task);
            if (!closed) throw unavailable;
        }
    }

    void tick(Task task) {
        synchronized (task) {
            if (closed || task.running || tasks.get(task.run) != task) return;
            task.running = true;
            task.wake = false;
        }
        boolean again = false;
        long delay = intervalMs;
        try {
            var row = db.read(c -> models.row(c, task.actor, task.run, false));
            if (!owns(row, task.attempt)) return;
            var saved = result(row);
            var async = state(saved);
            String job = job(saved);
            if (job.isBlank()) {
                unknown(task.actor, task.run, task.attempt, "MODEL_ASYNC_SUBMISSION_UNKNOWN");
                return;
            }
            if (async.path("deadlineAt").asLong() <= System.currentTimeMillis()
                    || async.path("pollCount").asInt() >= MAX_POLLS) {
                unknown(task.actor, task.run, task.attempt, "MODEL_ASYNC_TIMEOUT");
                return;
            }
            var snap = ModelConversations.parse(text(row, "snapshot_json"));
            String secret = credential(task.actor, snap);
            if (async.has("cancelIntentAt")
                    && !async.has("cancelDispatchAt")
                    && !async.has("cancelUnsupported")) dispatchCancel(task, snap, secret, job);
            if (!claimPoll(task, job)) return;
            var status =
                    ModelAsyncMediaProvider.poll(
                            resources,
                            snap,
                            secret,
                            job,
                            call -> transport(task.run, "poll", call));
            task.failures = 0;
            if (status.state() == ModelAsyncMediaProvider.State.PENDING) {
                pending(task, status);
                again = true;
                delay = intervalMs;
            } else if (status.state() == ModelAsyncMediaProvider.State.SUCCEEDED) {
                if (status.assets().isEmpty()) {
                    unknown(task.actor, task.run, task.attempt, "MODEL_ASYNC_OUTPUT_MISSING");
                    return;
                }
                complete(task, snap, status, secret);
            } else if (status.state() == ModelAsyncMediaProvider.State.FAILED
                    || status.state() == ModelAsyncMediaProvider.State.CANCELLED)
                terminal(task, status);
            else unknown(task.actor, task.run, task.attempt, "MODEL_ASYNC_STATUS_UNKNOWN");
        } catch (Exception e) {
            try {
                if (++task.failures < 3
                        && !(e instanceof ConfigurationStore.Failure f && f.status < 500)) {
                    again = true;
                    delay = intervalMs >= 5000 ? 15000 : intervalMs * (1L << task.failures);
                } else
                    unknown(
                            task.actor,
                            task.run,
                            task.attempt,
                            e instanceof ConfigurationStore.Failure f && f.status < 500
                                    ? f.getMessage()
                                    : "MODEL_ASYNC_STATUS_UNKNOWN");
            } catch (Exception persistence) {
                ModelConversations.diagnostic(task.run, persistence);
            }
        } finally {
            transports.remove(task.run + ":poll");
            transports.remove(task.run + ":cancel");
            synchronized (task) {
                task.running = false;
                if (again && !closed && tasks.get(task.run) == task) {
                    long next = task.wake ? 0 : delay;
                    enqueue(task, next);
                } else tasks.remove(task.run, task);
            }
            models.notifyChange(task.run);
        }
    }

    /** Persist the observation budget before any outbound request. */
    boolean claimPoll(Task task, String job) throws Exception {
        return db.tx(
                c -> {
                    var current = models.row(c, task.actor, task.run, true);
                    if (!owns(current, task.attempt)) return false;
                    var body = result(current);
                    if (!job.equals(job(body))) return false;
                    var state = state(body);
                    state.put("pollCount", state.path("pollCount").asInt() + 1)
                            .put("lastPollAt", System.currentTimeMillis());
                    ModelPollProgress.save(c, current, state);
                    return true;
                });
    }

    void pending(Task task, ModelAsyncMediaProvider.Status status) throws Exception {
        db.tx(
                c -> {
                    var row = models.row(c, task.actor, task.run, true);
                    if (!owns(row, task.attempt) || !status.jobId().equals(job(result(row))))
                        return null;
                    var result = result(row);
                    var async = state(result);
                    boolean changed = !async.path("lastState").asText().equals("pending");
                    async.put("lastState", "pending")
                            .put("lastCheckedAt", System.currentTimeMillis());
                    String nextStatus =
                            async.has("cancelIntentAt") ? "cancel_requested" : "running";
                    ModelPollProgress.save(c, row, async);
                    if (!nextStatus.equals(text(row, "status")))
                        update(
                                c,
                                "UPDATE studio_model_run_view SET status=? WHERE id=?",
                                nextStatus,
                                task.run);
                    if (changed)
                        models.event(c, task.run, task.attempt, "running", status.evidence());
                    return null;
                });
    }

    void dispatchCancel(Task task, JsonNode snapshot, String secret, String job) throws Exception {
        boolean send =
                db.tx(
                        c -> {
                            var row = models.row(c, task.actor, task.run, true);
                            if (!owns(row, task.attempt) || !job.equals(job(result(row))))
                                return false;
                            var result = result(row);
                            var async = state(result);
                            if (async.has("cancelDispatchAt") || async.has("cancelUnsupported"))
                                return false;
                            if (snapshot.at("/endpoint/cancelUrlTemplate").asText().isBlank()) {
                                async.put("cancelUnsupported", true);
                                result.set("async", async);
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET result_json=? WHERE id=?",
                                        io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                                        task.run);
                                models.event(
                                        c,
                                        task.run,
                                        task.attempt,
                                        "cancel.unsupported",
                                        ModelConversations.object()
                                                .put("providerCancellationConfirmed", false));
                                return false;
                            }
                            async.put("cancelDispatchAt", System.currentTimeMillis())
                                    .put("cancelState", "unknown");
                            result.set("async", async);
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET result_json=? WHERE id=?",
                                    io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                                    task.run);
                            return true;
                        });
        if (!send) return;
        ModelAsyncMediaProvider.CancelReceipt receipt = null;
        try {
            receipt =
                    ModelAsyncMediaProvider.cancel(
                            resources,
                            snapshot,
                            secret,
                            job,
                            call -> transport(task.run, "cancel", call));
        } catch (Exception ignored) {
            /* Cancellation can have executed: claim remains durable; only GET can resolve it. */
        }
        final var received = receipt;
        db.tx(
                c -> {
                    var row = models.row(c, task.actor, task.run, true);
                    if (!owns(row, task.attempt)) return null;
                    var result = result(row);
                    var async = state(result);
                    async.put("cancelState", received == null ? "unknown" : "acknowledged");
                    if (received != null) async.set("cancelReceipt", received.evidence());
                    result.set("async", async);
                    update(
                            c,
                            "UPDATE studio_model_run_view SET result_json=? WHERE id=?",
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                            task.run);
                    models.event(
                            c,
                            task.run,
                            task.attempt,
                            "cancel.receipt",
                            ModelConversations.object()
                                    .put("acknowledged", received != null)
                                    .put("providerCancellationConfirmed", false));
                    return null;
                });
        if (received != null
                && received.confirmedState() == ModelAsyncMediaProvider.State.CANCELLED)
            terminal(
                    task,
                    new ModelAsyncMediaProvider.Status(
                            job,
                            ModelAsyncMediaProvider.State.CANCELLED,
                            List.of(),
                            null,
                            null,
                            null,
                            received.evidence()));
    }

    void terminal(Task task, ModelAsyncMediaProvider.Status status) throws Exception {
        db.tx(
                c -> {
                    var row = models.row(c, task.actor, task.run, true);
                    if (!owns(row, task.attempt) || !status.jobId().equals(job(result(row))))
                        return null;
                    var result = result(row);
                    var async = state(result);
                    String terminal =
                            status.state() == ModelAsyncMediaProvider.State.CANCELLED
                                    ? "cancelled"
                                    : "failed";
                    async.put("lastState", terminal)
                            .put("lastCheckedAt", System.currentTimeMillis());
                    ModelPollProgress.save(c, row, async);
                    result.set("async", async);
                    update(
                            c,
                            "UPDATE studio_model_run_view SET status=?,result_json=?,"
                                    + "usage_json=COALESCE(?,usage_json)"
                                    + ",error_code=?,ended_at=? WHERE id=?",
                            terminal,
                            document(c, json(result)),
                            document(
                                    c,
                                    status.usage() == null
                                            ? null
                                            : json(ModelConversations.usage(status.usage()))),
                            terminal.equals("failed")
                                    ? Objects.toString(status.errorCode(), "MODEL_ASYNC_FAILED")
                                    : null,
                            System.currentTimeMillis(),
                            task.run);
                    models.event(
                            c,
                            task.run,
                            task.attempt,
                            terminal,
                            ModelConversations.object()
                                    .put(
                                            "providerCancellationConfirmed",
                                            terminal.equals("cancelled")));
                    return null;
                });
    }

    void complete(
            Task task, JsonNode snapshot, ModelAsyncMediaProvider.Status status, String secret)
            throws Exception {
        try {
            var receipt =
                    models.getModelAssets()
                            .generated
                            .stageAsync(
                                    models,
                                    task.actor,
                                    task.run,
                                    task.attempt,
                                    snapshot,
                                    status,
                                    secret);
            if (receipt == null) return;
            for (var asset : receipt.path("artifacts")) {
                try {
                    models.getModelAssets().generated.retry(task.actor, asset.path("id").asText());
                } catch (Exception ignored) {
                    /* Retry is storage-only via explicit artifact route. */
                }
            }
            db.tx(
                    c -> {
                        var row = models.row(c, task.actor, task.run, true);
                        if (!owns(row, task.attempt)) return null;
                        var result = result(row);
                        var artifacts =
                                models.getModelAssets()
                                        .generated
                                        .views(c, task.actor, task.run, task.attempt, result);
                        boolean ready =
                                artifacts.size() == result.path("artifacts").size()
                                        && !artifacts.isEmpty();
                        for (var asset : artifacts)
                            ready &= asset.path("status").asText().equals("ready");
                        result.set("artifacts", artifacts);
                        result.put("assetStatus", ready ? "ready" : "archive_failed");
                        var async = state(result);
                        async.put("lastState", "succeeded")
                                .put("lastCheckedAt", System.currentTimeMillis());
                        ModelPollProgress.save(c, row, async);
                        result.set("async", async);
                        update(
                                c,
                                "UPDATE studio_model_run_view SET"
                                    + " status='succeeded',result_json=?,error_code=?,ended_at=?"
                                    + " WHERE id=?",
                                io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                                ready
                                        ? null
                                        : snapshot.path("operation").asText().equals("video")
                                                ? "VIDEO_ARCHIVE_FAILED"
                                                : "IMAGE_ARCHIVE_FAILED",
                                System.currentTimeMillis(),
                                task.run);
                        models.event(
                                c,
                                task.run,
                                task.attempt,
                                "succeeded",
                                ModelConversations.object()
                                        .put("status", "succeeded")
                                        .put("providerJobId", status.jobId()));
                        return null;
                    });
        } catch (Exception e) {
            if (models.repairConfirmedGeneration(task.actor, task.run, task.attempt)) return;
            throw e;
        }
    }

    void unknown(Accounts.Actor actor, String run, String attempt, String code) throws Exception {
        db.tx(
                c -> {
                    var row = models.row(c, actor, run, true);
                    if (!owns(row, attempt)) return null;
                    update(
                            c,
                            "UPDATE studio_model_run_view SET"
                                + " status='submitting_unknown',error_code=?,ended_at=? WHERE id=?",
                            code,
                            System.currentTimeMillis(),
                            run);
                    models.event(
                            c,
                            run,
                            attempt,
                            "submitting_unknown",
                            ModelConversations.object().put("reason", code));
                    return null;
                });
    }

    JsonNode cancel(Accounts.Actor actor, String run) throws Exception {
        String attempt =
                db.tx(
                        c -> {
                            resources.writeContext(c, actor);
                            var row = models.row(c, actor, run, true);
                            if (!ModelConversations.ACTIVE.contains(text(row, "status"))
                                    && !text(row, "status").equals("submitting_unknown"))
                                return text(row, "attempt_id");
                            var result = result(row);
                            var async = state(result);
                            if (async.has("cancelIntentAt")) return text(row, "attempt_id");
                            async.put("cancelIntentAt", System.currentTimeMillis());
                            result.set("async", async);
                            String next =
                                    text(row, "status").equals("queued")
                                            ? "cancelled"
                                            : text(row, "status").equals("submitting_unknown")
                                                    ? "submitting_unknown"
                                                    : "cancel_requested";
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET"
                                            + " status=?,result_json=?,ended_at=? WHERE id=?",
                                    next,
                                    io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                                    next.equals("cancelled") ? System.currentTimeMillis() : null,
                                    run);
                            models.event(
                                    c,
                                    run,
                                    text(row, "attempt_id"),
                                    next,
                                    ModelConversations.object()
                                            .put("providerCancellationConfirmed", false)
                                            .put(
                                                    "cancelledBeforeSubmission",
                                                    next.equals("cancelled")));
                            return text(row, "attempt_id");
                        });
        var row = db.read(c -> models.row(c, actor, run, false));
        if (!job(result(row)).isBlank() && owns(row, attempt)) schedule(actor, run, attempt, 0);
        models.notifyChange(run);
        return models.get(actor, run);
    }

    JsonNode reconcile(Accounts.Actor actor, String run, JsonNode input) throws Exception {
        fields(input, "providerJobId", "ownershipConfirmed", "ownershipEvidence");
        if (input.has("providerJobId")) {
            String requested = required(input, "providerJobId", 200);
            if (!requested.matches("[A-Za-z0-9_-]+")) throw fail(400, "INVALID_PROVIDER_JOB_ID");
            var saved = db.read(c -> result(models.row(c, actor, run, false)));
            if (!requested.equals(job(saved))) throw fail(409, "PROVIDER_JOB_CONFLICT");
        }
        if (input.has("ownershipConfirmed") && !input.path("ownershipConfirmed").isBoolean())
            throw fail(400, "INVALID_OWNERSHIP_CONFIRMATION");
        if (input.has("ownershipEvidence")
                && (!input.path("ownershipEvidence").isTextual()
                        || input.path("ownershipEvidence").asText().length() > 500))
            throw fail(400, "INVALID_OWNERSHIP_EVIDENCE");
        return reconcile(actor, run);
    }

    JsonNode reconcile(Accounts.Actor actor, String run) throws Exception {
        String attempt =
                db.tx(
                        c -> {
                            resources.writeContext(c, actor);
                            var row = models.row(c, actor, run, true);
                            if (!isSnapshot(ModelConversations.parse(text(row, "snapshot_json"))))
                                throw fail(400, "MODEL_RECONCILE_NOT_APPLICABLE");
                            var result = result(row);
                            if (job(result).isBlank()) throw fail(409, "MODEL_ASYNC_JOB_UNKNOWN");
                            if (Set.of("succeeded", "failed", "cancelled")
                                    .contains(text(row, "status"))) return null;
                            if (!text(row, "owner_epoch").equals(models.epoch))
                                throw fail(409, "MODEL_RUN_OWNER_CHANGED");
                            var async = state(result);
                            async.put("deadlineAt", System.currentTimeMillis() + windowMs)
                                    .put("pollCount", 0);
                            ModelPollProgress.save(c, row, async);
                            result.set("async", async);
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET"
                                        + " status=?,result_json=?,error_code=NULL,ended_at=NULL"
                                        + " WHERE id=?",
                                    async.has("cancelIntentAt") ? "cancel_requested" : "running",
                                    io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                                    run);
                            models.event(
                                    c,
                                    run,
                                    text(row, "attempt_id"),
                                    "running",
                                    ModelConversations.object()
                                            .put("reconcile", true)
                                            .put("providerJobId", job(result)));
                            return text(row, "attempt_id");
                        });
        if (attempt != null) schedule(actor, run, attempt, 0);
        return models.get(actor, run);
    }

    void recover() throws Exception {
        record Resume(Accounts.Actor actor, String run, String attempt) {}
        String cursor = "";
        while (!closed) {
            final String after = cursor;
            var page =
                    db.read(
                            c ->
                                    rows(
                                            c,
                                            "SELECT id FROM studio_model_run_view WHERE id>? AND"
                                                + " status IN"
                                                + " ('submitting','running','cancel_requested','submitting_unknown')"
                                                + " AND result_json IS NOT NULL AND owner_epoch<>?"
                                                + " ORDER BY id LIMIT 64",
                                            after,
                                            models.epoch));
            if (page.isEmpty()) break;
            var resume =
                    db.tx(
                            c -> {
                                var out = new ArrayList<Resume>();
                                for (var candidate : page) {
                                    var row =
                                            one(
                                                    c,
                                                    ModelPollProgress.select()
                                                            + " WHERE r.id=? FOR UPDATE",
                                                    text(candidate, "id"));
                                    if (row == null
                                            || text(row, "owner_epoch").equals(models.epoch)
                                            || !Set.of(
                                                            "submitting",
                                                            "running",
                                                            "cancel_requested",
                                                            "submitting_unknown")
                                                    .contains(text(row, "status"))) continue;
                                    var snap = ModelConversations.parse(text(row, "snapshot_json"));
                                    var result = result(row);
                                    if (!isSnapshot(snap)
                                            || job(result).isBlank()
                                            || result.path("generationStatus")
                                                    .asText()
                                                    .equals("succeeded")) continue;
                                    var membership =
                                            one(
                                                    c,
                                                    Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                                                    text(row, "user_id"),
                                                    text(row, "space_id"));
                                    if (membership == null
                                            || !text(membership, "tenant_id")
                                                    .equals(text(row, "tenant_id"))) continue;
                                    // A recovered provider job is owned by the verified workspace
                                    // member, not by a browser session. Resource writers still
                                    // recheck that membership in their own transaction.
                                    var actor = Accounts.actor(membership, "");
                                    var async = state(result);
                                    String next =
                                            async.path("deadlineAt").asLong()
                                                            <= System.currentTimeMillis()
                                                    ? "submitting_unknown"
                                                    : async.has("cancelIntentAt")
                                                            ? "cancel_requested"
                                                            : "running";
                                    update(
                                            c,
                                            "UPDATE studio_model_run_view SET"
                                                + " owner_epoch=?,status=?,error_code=?,ended_at=?"
                                                + " WHERE id=?",
                                            models.epoch,
                                            next,
                                            next.equals("submitting_unknown")
                                                    ? "MODEL_ASYNC_TIMEOUT"
                                                    : null,
                                            next.equals("submitting_unknown")
                                                    ? System.currentTimeMillis()
                                                    : null,
                                            text(row, "id"));
                                    if (!next.equals("submitting_unknown"))
                                        out.add(
                                                new Resume(
                                                        actor,
                                                        text(row, "id"),
                                                        text(row, "attempt_id")));
                                }
                                return out;
                            });
            for (var item : resume) schedule(item.actor(), item.run(), item.attempt(), intervalMs);
            cursor = text(page.get(page.size() - 1), "id");
        }
    }

    public void close() {
        closed = true;
        tasks.values()
                .forEach(
                        task -> {
                            synchronized (task) {
                                if (task.future != null) task.future.cancel(false);
                            }
                        });
        tasks.clear();
        transports.values().forEach(Call::cancel);
        StudioExecutors.stop(scheduler);
    }
}
