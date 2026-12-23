package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import okhttp3.Call;

import java.util.Set;

/** Executes chat, speech, structured and synchronous media runs, plus startup recovery. */
final class ModelRunExecutor {
    private final ModelConversations owner;
    private final Resources resources;
    private final Jdbc db;

    ModelRunExecutor(ModelConversations owner, Resources resources, Jdbc db) {
        this.owner = owner;
        this.resources = resources;
        this.db = db;
    }

    private void registerCall(Accounts.Actor a, String id, String attempt, Call call) {
        owner.calls.put(attempt, call);
        try {
            var current = owner.get(a, id);
            if (!ModelConversations.ACTIVE.contains(current.path("status").asText())
                    || !current.path("attemptId").asText().equals(attempt))
                call.cancel();
        } catch (Exception e) {
            call.cancel();
        }
    }

    private static JsonNode requestEvidence(JsonNode s) {
        String op = s.path("operation").asText();
        JsonNode raw =
                ModelAsyncRuns.isSnapshot(s)
                        ? ModelAsyncRuns.request(s)
                        : ModelMediaProvider.OPERATIONS.contains(op)
                                ? ModelMediaProvider.request(s)
                                : ModelStructuredProvider.OPERATIONS.contains(op)
                                        ? ModelStructuredProvider.request(s)
                                        : ModelSpeechProvider.OPERATIONS.contains(op)
                                                ? ModelSpeechProvider.request(s)
                                                : ModelProvider.request(s);
        return ModelAssets.evidence(raw);
    }

    void execute(Accounts.Actor a, String id, String expectedAttempt) {
        var buffer = new StringBuilder();
        var usage = ModelConversations.object();
        try {
            var snap =
                    db.tx(
                            c -> {
                                var r = owner.row(c, a, id, true);
                                if (!text(r, "status").equals("queued")
                                        || !text(r, "owner_epoch").equals(owner.epoch)
                                        || !text(r, "attempt_id").equals(expectedAttempt))
                                    return null;
                                var s = ModelConversations.parse(text(r, "snapshot_json"));
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET"
                                                + " status='submitting',request_json=? WHERE id=?",
                                        Jdbc.document(c, json(requestEvidence(s))),
                                        id);
                                owner.event(c, id, text(r, "attempt_id"), "submitting", ModelConversations.object());
                                return s;
                            });
            if (snap == null) return;
            owner.notifyChange(id);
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
            String op = snap.path("operation").asText();
            if (ModelAsyncRuns.isSnapshot(snap)) {
                owner.asyncRuns.submit(a, id, expectedAttempt, snap, secret);
                return;
            }
            if (ModelMediaProvider.OPERATIONS.contains(op)) {
                executeMedia(a, id, expectedAttempt, snap, secret);
                return;
            }
            if (ModelStructuredProvider.OPERATIONS.contains(op)) {
                executeStructured(a, id, expectedAttempt, snap, secret);
                return;
            }
            if (ModelSpeechProvider.OPERATIONS.contains(op)) {
                executeSpeech(a, id, expectedAttempt, snap, secret);
                return;
            }
            var modelAssets = owner.getModelAssets();
            JsonNode wire = modelAssets == null ? snap : modelAssets.hydrate(a, snap);
            db.tx(
                    c -> {
                        var current = owner.row(c, a, id, true);
                        if (text(current, "attempt_id").equals(expectedAttempt)
                                && text(current, "owner_epoch").equals(owner.epoch)
                                && ModelConversations.ACTIVE.contains(text(current, "status")))
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET request_json=? WHERE id=?",
                                    Jdbc.document(c, json(ModelAssets.evidence(ModelProvider.request(wire)))),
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
                            registerCall(a, id, expectedAttempt, call);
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
                ModelConversations.diagnostic(id, persistence);
            }
        } catch (Exception e) {
            try {
                progress(a, id, expectedAttempt, buffer.toString());
                String unknownCode =
                        db.read(
                                c ->
                                        ModelStructuredProvider.OPERATIONS.contains(
                                                        ModelConversations.parse(
                                                                        text(
                                                                                owner.row(c, a, id, false),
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
                ModelConversations.diagnostic(id, persistence);
            }
        } finally {
            owner.calls.remove(expectedAttempt);
            owner.notifyChange(id);
        }
    }

    void executeSpeech(Accounts.Actor a, String id, String attempt, JsonNode snap, String secret) {
        var modelAssets = owner.getModelAssets();
        boolean confirmed = false;
        try {
            try (var result =
                    ModelSpeechProvider.executeFile(
                            resources,
                            snap,
                            secret,
                            pin -> modelAssets.openPinFile(a, pin),
                            call -> registerCall(a, id, attempt, call),
                            modelAssets.maxBytes)) {
                confirmed = true;
                if (snap.path("operation").asText().equals("asr")) {
                    persistAsrResult(a, id, attempt, result);
                    return;
                }
                var receipt = modelAssets.generated.stageSpeech(owner, a, id, attempt, snap, result);
                if (receipt == null) return;
                owner.notifyChange(id);
                archiveGeneratedArtifacts(a, receipt);
                finalizeGeneratedRun(a, id, attempt, "tts", "AUDIO_ARCHIVE_FAILED", false);
            }
        } catch (Exception e) {
            handleGenerationFailure(a, id, attempt, confirmed, e,
                    "SPEECH_RESULT_PERSISTENCE_UNKNOWN", "MODEL_SPEECH_RESULT_UNKNOWN");
        } finally {
            owner.calls.remove(attempt);
            owner.notifyChange(id);
        }
    }

    private void persistAsrResult(
            Accounts.Actor a, String id, String attempt, ModelSpeechProvider.FileResult result)
            throws Exception {
        db.tx(
                c -> {
                    var current = owner.row(c, a, id, true);
                    if (!text(current, "attempt_id").equals(attempt)
                            || !text(current, "owner_epoch").equals(owner.epoch)
                            || !ModelConversations.ACTIVE.contains(text(current, "status")))
                        return null;
                    var rawUsage = result.usage() == null ? ModelConversations.object() : result.usage();
                    var seconds =
                            rawUsage.has("audio_seconds")
                                    ? rawUsage.path("audio_seconds")
                                    : rawUsage.has("seconds")
                                            ? rawUsage.path("seconds")
                                            : rawUsage.has("duration")
                                                    ? rawUsage.path("duration")
                                                    : result.evidence().path("duration");
                    var measured =
                            result.usage() == null && seconds.isMissingNode()
                                    ? null
                                    : (ObjectNode) ModelConversations.usage(rawUsage);
                    if (measured != null && (seconds.isNumber() || seconds.isTextual()))
                        measured.put("audioSeconds", seconds.asText());
                    update(
                            c,
                            "UPDATE studio_model_run_view SET"
                                + " status='succeeded',output_text=?,result_json=?,usage_json=?,ended_at=?"
                                + " WHERE id=?",
                            result.text(),
                            Jdbc.document(c, json(result.evidence())),
                            Jdbc.document(c, measured == null ? null : json(measured)),
                            System.currentTimeMillis(),
                            id);
                    if (!result.text().isEmpty())
                        owner.event(
                                c,
                                id,
                                attempt,
                                "output",
                                ModelConversations.object().put("text", result.text()).put("offset", 0));
                    owner.event(
                            c,
                            id,
                            attempt,
                            "result.updated",
                            ModelConversations.object().put("operation", "asr").put("resultStored", true));
                    owner.event(
                            c,
                            id,
                            attempt,
                            "succeeded",
                            ModelConversations.object().put("status", "succeeded"));
                    return null;
                });
    }

    void executeStructured(Accounts.Actor a, String id, String attempt, JsonNode snap, String secret)
            throws Exception {
        var result =
                ModelStructuredProvider.execute(
                        resources,
                        snap,
                        secret,
                        new ModelProvider.Sink() {
                            public void call(Call call) {
                                registerCall(a, id, attempt, call);
                            }

                            public void delta(String text) {
                                throw new IllegalStateException(
                                        "Structured operation cannot emit chat deltas");
                            }

                            public void usage(JsonNode ignored) {}
                        });
        db.tx(
                c -> {
                    var current = owner.row(c, a, id, true);
                    if (!text(current, "attempt_id").equals(attempt)
                            || !text(current, "owner_epoch").equals(owner.epoch)
                            || !ModelConversations.ACTIVE.contains(text(current, "status")))
                        return null;
                    update(
                            c,
                            "UPDATE studio_model_run_view SET"
                                + " status='succeeded',result_json=?,usage_json=?,ended_at=? WHERE"
                                + " id=?",
                            Jdbc.document(c, json(result.result())),
                            Jdbc.document(
                                    c,
                                    result.usage() == null
                                            ? null
                                            : json(ModelConversations.usage(result.usage()))),
                            System.currentTimeMillis(),
                            id);
                    owner.event(
                            c,
                            id,
                            attempt,
                            "result.updated",
                            ModelConversations.object()
                                    .put("operation", snap.path("operation").asText())
                                    .put("resultStored", true));
                    owner.event(c, id, attempt, "succeeded", ModelConversations.object().put("status", "succeeded"));
                    return null;
                });
        owner.notifyChange(id);
    }

    void executeMedia(Accounts.Actor a, String id, String attempt, JsonNode snap, String secret) {
        var modelAssets = owner.getModelAssets();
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
                            call -> registerCall(a, id, attempt, call));
            confirmed = true;
            var receipt = modelAssets.generated.stage(owner, a, id, attempt, snap, result);
            if (receipt == null) return;
            owner.notifyChange(id);
            archiveGeneratedArtifacts(a, receipt);
            finalizeGeneratedRun(a, id, attempt, null, "IMAGE_ARCHIVE_FAILED", true);
        } catch (Exception e) {
            handleGenerationFailure(a, id, attempt, confirmed, e,
                    "IMAGE_RESULT_PERSISTENCE_UNKNOWN", "MODEL_IMAGE_RESULT_UNKNOWN");
        } finally {
            owner.calls.remove(attempt);
            owner.notifyChange(id);
        }
    }

    private void archiveGeneratedArtifacts(Accounts.Actor a, JsonNode receipt) {
        var generated = owner.getModelAssets().generated;
        for (var artifact : receipt.path("artifacts")) {
            try {
                generated.retry(a, artifact.path("id").asText());
            } catch (Exception archiveFailure) {
                /* Keep confirmed output; retry archival independently. */
            }
        }
    }

    private void finalizeGeneratedRun(
            Accounts.Actor a,
            String id,
            String attempt,
            String operationLabel,
            String archiveFailureCode,
            boolean emitSavedAsResult)
            throws Exception {
        var generated = owner.getModelAssets().generated;
        db.tx(
                c -> {
                    var current = owner.row(c, a, id, true);
                    if (!text(current, "attempt_id").equals(attempt)
                            || !text(current, "owner_epoch").equals(owner.epoch)
                            || !ModelConversations.ACTIVE.contains(text(current, "status")))
                        return null;
                    var saved = (ObjectNode) ModelConversations.parse(text(current, "result_json"));
                    var artifacts = generated.views(c, a, id, attempt, saved);
                    boolean ready = !artifacts.isEmpty();
                    for (var artifact : artifacts) {
                        ready &= artifact.path("status").asText().equals("ready");
                        owner.event(c, id, attempt, "artifact.created", artifact);
                    }
                    saved.set("artifacts", artifacts);
                    saved.put("assetStatus", ready ? "ready" : "archive_failed");
                    update(
                            c,
                            "UPDATE studio_model_run_view SET"
                                + " status='succeeded',error_code=?,result_json=?,ended_at=?"
                                + " WHERE id=?",
                            ready ? null : archiveFailureCode,
                            Jdbc.document(c, json(saved)),
                            System.currentTimeMillis(),
                            id);
                    owner.event(
                            c,
                            id,
                            attempt,
                            "result.updated",
                            emitSavedAsResult
                                    ? saved
                                    : ModelConversations.object()
                                            .put("operation", operationLabel)
                                            .put("resultStored", true));
                    owner.event(c, id, attempt, "succeeded", ModelConversations.object().put("status", "succeeded"));
                    return null;
                });
    }

    private void handleGenerationFailure(
            Accounts.Actor a,
            String id,
            String attempt,
            boolean confirmed,
            Exception e,
            String confirmedCode,
            String unknownCode) {
        try {
            if (confirmed && repairConfirmedGeneration(a, id, attempt)) return;
            String code =
                    confirmed
                            ? confirmedCode
                            : e instanceof ConfigurationStore.Failure ? e.getMessage() : unknownCode;
            finish(
                    a,
                    id,
                    attempt,
                    confirmed || !(e instanceof ConfigurationStore.Failure) ? "submitting_unknown" : "failed",
                    code,
                    null,
                    null);
        } catch (Exception persistence) {
            ModelConversations.diagnostic(id, persistence);
        }
    }

    boolean repairConfirmedGeneration(Accounts.Actor a, String id, String attempt) throws Exception {
        var generated = owner.getModelAssets().generated;
        return db.tx(
                c -> {
                    var current = owner.row(c, a, id, true);
                    if (!text(current, "attempt_id").equals(attempt)
                            || !text(current, "owner_epoch").equals(owner.epoch)
                            || !ModelConversations.ACTIVE.contains(text(current, "status")))
                        return true;
                    var receipt = ModelConversations.parse(text(current, "result_json"));
                    if (!receipt.path("generationStatus").asText().equals("succeeded")
                            || !receipt.path("artifacts").isArray()
                            || receipt.path("artifacts").isEmpty()) return false;
                    var actual = generated.views(c, a, id, attempt, receipt);
                    boolean ready = actual.size() == receipt.path("artifacts").size();
                    for (var item : actual) ready &= item.path("status").asText().equals("ready");
                    var result = (ObjectNode) receipt.deepCopy();
                    if (actual.size() == receipt.path("artifacts").size()) result.set("artifacts", actual);
                    result.put("assetStatus", ready ? "ready" : "archive_failed");
                    String error = ModelConversations.archiveError(ModelConversations.parse(text(current, "snapshot_json")));
                    update(
                            c,
                            "UPDATE studio_model_run_view SET"
                                + " status='succeeded',error_code=?,result_json=?,ended_at=? WHERE"
                                + " id=?",
                            ready ? null : error,
                            Jdbc.document(c, json(result)),
                            System.currentTimeMillis(),
                            id);
                    owner.event(
                            c,
                            id,
                            attempt,
                            "succeeded",
                            ModelConversations.object()
                                    .put("status", "succeeded")
                                    .put("reason", "CONFIRMED_GENERATION_FINALIZED"));
                    return true;
                });
    }

    void progress(Accounts.Actor a, String id, String expectedAttempt, String output) throws Exception {
        db.tx(
                c -> {
                    var r = owner.row(c, a, id, true);
                    if (ModelConversations.ACTIVE.contains(text(r, "status"))
                            && text(r, "owner_epoch").equals(owner.epoch)
                            && text(r, "attempt_id").equals(expectedAttempt)) {
                        update(
                                c,
                                "UPDATE studio_model_run_view SET status='running',output_text=?"
                                        + " WHERE id=?",
                                output,
                                id);
                        String previous = text(r, "output_text");
                        if (output.length() > previous.length())
                            owner.event(
                                    c,
                                    id,
                                    text(r, "attempt_id"),
                                    "output",
                                    ModelConversations.object()
                                            .put("text", output.substring(previous.length()))
                                            .put("offset", previous.length()));
                    }
                    return null;
                });
        owner.notifyChange(id);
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
                    var r = owner.row(c, a, id, true);
                    if (ModelConversations.ACTIVE.contains(text(r, "status"))
                            && text(r, "owner_epoch").equals(owner.epoch)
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
                                Jdbc.document(
                                        c,
                                        usage == null ? null : json(ModelConversations.usage(usage))),
                                id);
                        owner.event(c, id, text(r, "attempt_id"), status, ModelConversations.object().put("status", status));
                    }
                    return null;
                });
        owner.notifyChange(id);
    }

    void recover() throws Exception {
        owner.asyncRuns.recover();
        String cursor = "";
        while (!owner.closed) {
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
                                            owner.epoch));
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
                                    || text(r, "owner_epoch").equals(owner.epoch)
                                    || !Set.of(
                                                    "queued",
                                                    "submitting",
                                                    "running",
                                                    "cancel_requested",
                                                    "submitting_unknown")
                                            .contains(text(r, "status"))) continue;
                            String id = text(r, "id");
                            var snap = ModelConversations.parse(text(r, "snapshot_json"));
                            String op = snap.path("operation").asText();
                            boolean generated =
                                    (ModelMediaProvider.OPERATIONS.contains(op) || Set.of("tts", "video").contains(op))
                                            && ModelConversations.parse(text(r, "result_json"))
                                                    .path("generationStatus")
                                                    .asText()
                                                    .equals("succeeded");
                            if (text(r, "status").equals("submitting_unknown") && !generated) continue;
                            String status = generated ? "succeeded" : "submitting_unknown",
                                    error = generated ? ModelConversations.archiveError(snap) : "PLATFORM_RESTARTED";
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET"
                                        + " owner_epoch=?,status=?,error_code=?,ended_at=? WHERE"
                                        + " id=?",
                                    owner.epoch,
                                    status,
                                    error,
                                    System.currentTimeMillis(),
                                    id);
                            owner.event(
                                    c,
                                    id,
                                    text(r, "attempt_id"),
                                    status,
                                    ModelConversations.object()
                                            .put(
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
}
