package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.AnalysisLedger.Key;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.validation.RequestFields;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import okhttp3.Call;

/** Same recognizers, separate authorities. No client-provided location or principal is accepted. */
public final class AssetAnalysisService {
    static final String SCHEMA = "asset-analysis.v1.schema.json";
    static final long MAX_BYTES = 32L * 1024 * 1024;
    private static final ContractValidator REQUEST = new ContractValidator(SCHEMA);
    private static final ContractValidator CANCEL = new ContractValidator(SCHEMA, "cancel");
    private static final ContractValidator OPTIONS = new ContractValidator(SCHEMA, "options");
    private static final Set<String> SAFE_ERRORS = Set.of("OCR_UNAVAILABLE", "OCR_FAILED", "OCR_TIMEOUT",
            "OCR_NO_TEXT", "OCR_BUSY", "OCR_OUTPUT_LIMIT", "MODEL_VISION_UNSUPPORTED",
            "MODEL_CHANGED", "VISION_OUTPUT_LIMIT", "VISION_EMPTY");
    private final ModelConversations models;
    private final AssetOcr ocr;
    private final AssetVision vision;
    private final AnalysisLedger ledger;
    private final ConcurrentMap<Key, Task> tasks = new ConcurrentHashMap<>();
    final AssetLibrary library;

    public AssetAnalysisService(ModelConversations models, PlatformConfiguration config) {
        this.models = models;
        library = new AssetLibrary(models.getModelAssets());
        ledger = new AnalysisLedger(models.resources);
        ocr = new AssetOcr(config);
        vision = new AssetVision(models);
    }

    public record AgentImage(String tenantId, String workspaceId, String userId,
            String sessionId, String runId, String fileId, long size, String sha256) {}

    @FunctionalInterface
    public interface AuthorizedReader {
        /** Reject unless this actor is still authorized for this exact session, turn and file. */
        byte[] open(Accounts.Actor actor, AgentImage expected) throws Exception;
    }

    private static final class Task {
        volatile boolean cancelled;
        volatile Call call;
        void stop() {
            cancelled = true;
            var active = call;
            if (active != null) active.cancel();
        }
    }

    private static String uuid(String id) {
        if (id == null || !id.equals(RequestFields.uuid(id))) throw fail(400, "INVALID_IDENTIFIER");
        return id;
    }

    private static String verify(byte[] bytes, long size, String hash) throws Exception {
        if (bytes == null || size < 1 || bytes.length != size || !ContentDigests.sha256(bytes).equals(hash))
            throw fail(409, "ASSET_HASH_MISMATCH");
        return ModelAssets.image(bytes).mime();
    }

    /** Trusted Java integration only. An id, a checksum or a previous receipt never grants access. */
    public JsonNode analyzeAuthorized(Accounts.Actor actor, AgentImage ref, AuthorizedReader reader,
            JsonNode options, BooleanSupplier cancelled) throws Exception {
        if (actor == null || ref == null || !actor.tenantId().equals(ref.tenantId())
                || !actor.spaceId().equals(ref.workspaceId()) || !actor.userId().equals(ref.userId()))
            throw fail(403, "ASSET_SCOPE_MISMATCH");
        if (!OPTIONS.valid(options) || ref.sha256() == null || !ref.sha256().matches("[0-9a-f]{64}"))
            throw fail(400, "INVALID_IMAGE_REQUEST");
        if (ref.size() < 1 || ref.size() > MAX_BYTES) throw fail(413, "ASSET_TOO_LARGE");
        String scope = "agent/" + uuid(ref.sessionId()) + "/" + uuid(ref.runId())
                + "/" + uuid(ref.fileId()) + "/" + ref.sha256();
        var key = AnalysisLedger.key(actor, scope, uuid(options.path("requestId").textValue()));
        models.db.read(c -> { models.getModelAssets().access(c, actor); return null; });
        if (cancelled.getAsBoolean()) throw new CancellationException();
        var bytes = reader.open(actor, ref);
        String mime = verify(bytes, ref.size(), ref.sha256());
        var request = options.deepCopy();
        var reservation = ledger.reserve(actor, key, request);
        if (!reservation.fresh()) return reservation.receipt();
        var task = new Task();
        return process(actor, key, task, prepareVision(actor, key, request), cancelled, part -> {
            // A long OCR pass must not implicitly extend a turn-scoped grant.
            if ("vision".equals(part) && request.path("mode").asText().equals("both")) {
                byte[] current = reader.open(actor, ref);
                verify(current, ref.size(), ref.sha256());
                return new Source(current, mime);
            }
            return new Source(bytes, mime);
        });
    }

    private static Key key(Accounts.Actor actor, JsonNode pin, String requestId) {
        return AnalysisLedger.key(actor, "model/" + pin.get("sessionId").asText() + "/"
                + pin.get("id").asText() + "/" + pin.get("versionId").asText(), requestId);
    }

    public JsonNode submit(Accounts.Actor actor, JsonNode input) throws Exception {
        if (!REQUEST.valid(input)) throw fail(400, "INVALID_IMAGE_REQUEST");
        JsonNode request = input.deepCopy();
        var pin = request.get("pin");
        var asset = library.requireReady(actor, pin);
        if (!asset.get("mime").asText().startsWith("image/")) throw fail(415, "IMAGE_INPUT_REQUIRED");
        if (asset.get("size").asLong() > MAX_BYTES) throw fail(413, "ASSET_TOO_LARGE");
        var key = key(actor, pin, request.get("requestId").asText());
        var admission = ledger.reserve(actor, key, request);
        if (!admission.fresh()) {
            library.requireReady(actor, pin);
            return admission.receipt();
        }
        var snapshot = prepareVision(actor, key, request);
        if (snapshot == null && "vision".equals(request.get("mode").asText()))
            return lookup(actor, pin, key.id());
        var task = new Task();
        tasks.put(key, task);
        try {
            models.executor.execute(() -> {
                try {
                    process(actor, key, task, snapshot, () -> false, part -> {
                        byte[] bytes = library.read(actor, pin, MAX_BYTES);
                        String mime = verify(bytes, asset.get("size").asLong(), pin.get("sha256").asText());
                        if (!asset.path("mime").asText().equals(mime)) throw fail(415, "ASSET_MIME_MISMATCH");
                        return new Source(bytes, mime);
                    });
                } catch (Exception e) {
                    // Do not retry an uncertain provider call, even if its receipt could not be written.
                    try { ledger.finish(key, null, failed("unknown", "ANALYSIS_UNKNOWN")); }
                    catch (Exception unavailable) {
                        // An unreadable ledger leaves a time-bounded running receipt, never a replay.
                        throw new IllegalStateException("ANALYSIS_RECEIPT_UNAVAILABLE");
                    }
                } finally {
                    tasks.remove(key, task);
                }
            });
        } catch (RejectedExecutionException busy) {
            tasks.remove(key, task);
            return ledger.finish(key, null, failed("failed", "ANALYSIS_BUSY"));
        }
        return lookup(actor, pin, key.id());
    }

    public JsonNode lookup(Accounts.Actor actor, JsonNode pin, String requestId) throws Exception {
        library.requireReady(actor, pin);
        var key = key(actor, pin, requestId);
        var receipt = requestId == null ? ledger.history(key) : ledger.get(key(actor, pin, uuid(requestId)));
        library.requireReady(actor, pin);
        return receipt;
    }

    public JsonNode cancel(Accounts.Actor actor, JsonNode input) throws Exception {
        if (!CANCEL.valid(input)) throw fail(400, "INVALID_IMAGE_REQUEST");
        var pin = input.get("pin");
        library.requireReady(actor, pin);
        var key = key(actor, pin, input.get("requestId").asText());
        var result = ledger.finish(key, null, JSON.createObjectNode().put("status", "cancelled"));
        Task task = tasks.get(key);
        if (task != null) task.stop();
        library.requireReady(actor, pin);
        return result;
    }

    JsonNode delete(Accounts.Actor actor, JsonNode pin) throws Exception {
        JsonNode result = library.delete(actor, pin);
        String scope = key(actor, pin, "").scope();
        tasks.forEach((k, task) -> {
            if (k.actor().equals(actor.userId()) && scope.equals(k.scope())) task.stop();
        });
        return result;
    }

    private record Source(byte[] bytes, String mime) {}
    private interface Load { Source open(String part) throws Exception; }

    private ObjectNode prepareVision(Accounts.Actor actor, Key key, JsonNode request) throws Exception {
        if ("ocr".equals(request.path("mode").asText())) return null;
        try {
            return vision.prepare(actor, request);
        } catch (Exception failure) {
            String code = failure instanceof Failure && SAFE_ERRORS.contains(failure.getMessage())
                    ? failure.getMessage() : "VISION_FAILED";
            ledger.finish(key, "vision", failed("failed", code));
            return null;
        }
    }

    private ObjectNode process(Accounts.Actor actor, Key key, Task task, ObjectNode snapshot,
            BooleanSupplier cancelled, Load source) throws Exception {
        BooleanSupplier stopped = () -> task.cancelled || cancelled.getAsBoolean()
                || Thread.currentThread().isInterrupted();
        for (String part : List.of("ocr", "vision")) {
            if (!AnalysisLedger.active(ledger.get(key), part)) continue;
            if (stopped.getAsBoolean()) break;
            Source image;
            try {
                image = source.open(part);
            } catch (Exception denied) {
                return ledger.finish(key, null, failed("failed", "ASSET_UNAVAILABLE"));
            }
            if (!AnalysisLedger.active(ledger.get(key), part) || stopped.getAsBoolean()) break;
            ObjectNode result;
            boolean local = "ocr".equals(part);
            try {
                if (local) {
                    result = JSON.createObjectNode().put("status", "succeeded")
                            .put("text", ocr.recognize(image.bytes(), stopped));
                } else {
                    // Cancel a blocking HTTP read as well as an active stream.
                    var watch = models.asyncRuns.scheduler.scheduleWithFixedDelay(() -> {
                        if (cancelled.getAsBoolean()) task.stop();
                    }, 200, 200, TimeUnit.MILLISECONDS);
                    try {
                        result = vision.analyze(actor, snapshot, image.bytes(), image.mime(), stopped,
                                call -> task.call = call);
                    } finally {
                        watch.cancel(false);
                        task.call = null;
                    }
                }
            } catch (Exception failure) {
                String code = failure instanceof Failure && SAFE_ERRORS.contains(failure.getMessage())
                        ? failure.getMessage() : local ? "OCR_FAILED" : "VISION_FAILED";
                result = !local && failure instanceof java.io.IOException
                        ? failed("unknown", "ANALYSIS_UNKNOWN") : failed("failed", code);
            }
            if (stopped.getAsBoolean()) break;
            ledger.finish(key, part, result);
        }
        if (stopped.getAsBoolean()) return ledger.finish(key, null,
                JSON.createObjectNode().put("status", "cancelled"));
        return ledger.get(key);
    }

    private static ObjectNode failed(String status, String error) {
        return JSON.createObjectNode().put("status", status).put("error", error);
    }
}
