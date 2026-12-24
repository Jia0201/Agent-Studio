package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import java.util.*;

/** Cancellation, reconciliation and startup recovery for async model media runs. */
final class ModelAsyncRecovery {
    private final ModelAsyncRuns runs;
    private final ModelConversations models;
    private final Resources resources;
    private final Jdbc db;

    ModelAsyncRecovery(ModelAsyncRuns runs) {
        this.runs = runs;
        this.models = runs.models;
        this.resources = runs.resources;
        this.db = runs.db;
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
                            var result = ModelAsyncRuns.result(row);
                            var async = ModelAsyncRuns.state(result);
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
                                    Jdbc.document(c, json(result)),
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
        if (!ModelAsyncRuns.job(ModelAsyncRuns.result(row)).isBlank() && runs.owns(row, attempt))
            runs.schedule(actor, run, attempt, 0);
        models.notifyChange(run);
        return models.get(actor, run);
    }

    JsonNode reconcile(Accounts.Actor actor, String run, JsonNode input) throws Exception {
        fields(input, "providerJobId", "ownershipConfirmed", "ownershipEvidence");
        if (input.has("providerJobId")) {
            String requested = required(input, "providerJobId", 200);
            if (!requested.matches("[A-Za-z0-9_-]+")) throw fail(400, "INVALID_PROVIDER_JOB_ID");
            var saved = db.read(c -> ModelAsyncRuns.result(models.row(c, actor, run, false)));
            if (!requested.equals(ModelAsyncRuns.job(saved))) throw fail(409, "PROVIDER_JOB_CONFLICT");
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
                            if (!ModelAsyncRuns.isSnapshot(ModelConversations.parse(text(row, "snapshot_json"))))
                                throw fail(400, "MODEL_RECONCILE_NOT_APPLICABLE");
                            var result = ModelAsyncRuns.result(row);
                            if (ModelAsyncRuns.job(result).isBlank()) throw fail(409, "MODEL_ASYNC_JOB_UNKNOWN");
                            if (Set.of("succeeded", "failed", "cancelled")
                                    .contains(text(row, "status"))) return null;
                            if (!text(row, "owner_epoch").equals(models.epoch))
                                throw fail(409, "MODEL_RUN_OWNER_CHANGED");
                            var async = ModelAsyncRuns.state(result);
                            async.put("deadlineAt", System.currentTimeMillis() + runs.windowMs)
                                    .put("pollCount", 0);
                            ModelPollProgress.save(c, row, async);
                            result.set("async", async);
                            update(
                                    c,
                                    "UPDATE studio_model_run_view SET"
                                        + " status=?,result_json=?,error_code=NULL,ended_at=NULL"
                                        + " WHERE id=?",
                                    async.has("cancelIntentAt") ? "cancel_requested" : "running",
                                    Jdbc.document(c, json(result)),
                                    run);
                            models.event(
                                    c,
                                    run,
                                    text(row, "attempt_id"),
                                    "running",
                                    ModelConversations.object()
                                            .put("reconcile", true)
                                            .put("providerJobId", ModelAsyncRuns.job(result)));
                            return text(row, "attempt_id");
                        });
        if (attempt != null) runs.schedule(actor, run, attempt, 0);
        return models.get(actor, run);
    }

    void recover() throws Exception {
        record Resume(Accounts.Actor actor, String run, String attempt) {}
        String cursor = "";
        while (!runs.closed) {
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
                                    var result = ModelAsyncRuns.result(row);
                                    if (!ModelAsyncRuns.isSnapshot(snap)
                                            || ModelAsyncRuns.job(result).isBlank()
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
                                    var actor = Accounts.actor(membership, "");
                                    var async = ModelAsyncRuns.state(result);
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
            for (var item : resume) runs.schedule(item.actor(), item.run(), item.attempt(), runs.intervalMs);
            cursor = text(page.get(page.size() - 1), "id");
        }
    }

    void complete(
            ModelAsyncRuns.Task task,
            JsonNode snapshot,
            ModelAsyncMediaProvider.Status status,
            String secret)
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
                        if (!runs.owns(row, task.attempt)) return null;
                        var result = ModelAsyncRuns.result(row);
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
                        var async = ModelAsyncRuns.state(result);
                        async.put("lastState", "succeeded")
                                .put("lastCheckedAt", System.currentTimeMillis());
                        ModelPollProgress.save(c, row, async);
                        result.set("async", async);
                        update(
                                c,
                                "UPDATE studio_model_run_view SET"
                                    + " status='succeeded',result_json=?,error_code=?,ended_at=?"
                                    + " WHERE id=?",
                                io.agentstudio.platform.persistence.Jdbc.document(c, json(result)),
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
                    if (!runs.owns(row, attempt)) return null;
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
}
