package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillPackagesApi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/**
 * Confirmed generated outputs survive archive failure; retry only reads the original encrypted
 * source.
 */
final class ModelGeneratedAssets {
    final ModelAssets assets;
    final Resources resources;
    final Path directory;
    final Object[] locks;
    private final GeneratedAssetSpool spool;
    private final GeneratedAssetArchiver archiver;

    ModelGeneratedAssets(ModelAssets assets, Path directory) throws IOException {
        this.assets = assets;
        this.resources = assets.resources;
        this.spool = new GeneratedAssetSpool(assets, directory);
        this.directory = spool.directory;
        this.archiver = new GeneratedAssetArchiver(assets, spool);
        this.locks = archiver.locks;
    }

    String scope(Accounts.Actor a, String key) { return spool.scope(a, key); }

    Path path(String key) { return spool.path(key); }

    ObjectNode spool(Accounts.Actor a, ModelMediaProvider.ImageSource source) throws Exception {
        return spool.spool(a, source);
    }

    ModelMediaProvider.ImageSource source(Accounts.Actor a, JsonNode record) throws Exception {
        return spool.source(a, record);
    }

    ObjectNode spoolFile(Accounts.Actor actor, Path plain) throws Exception {
        return spool.spoolFile(actor, plain);
    }

    ModelAssets.OpenedFile openSourceFile(Accounts.Actor actor, JsonNode record) throws Exception {
        return spool.openSourceFile(actor, record);
    }

    void downloadFile(Accounts.Actor actor, JsonNode record, ModelMediaProvider.ImageSource source, Path file)
            throws Exception {
        spool.downloadFile(actor, record, source, file);
    }

    static void checkCategory(JsonNode record, ModelAssets.ImageInfo info) {
        GeneratedAssetSpool.checkCategory(record, info);
    }

    ObjectNode metadata(
            Accounts.Actor actor, String run, String attempt, JsonNode snapshot, String category, int index) {
        return ModelConversations.object()
                .put(
                        "name",
                        (category.equals("videos")
                                        ? "video-"
                                        : category.equals("audios") ? "speech-" : "image-")
                                + index
                                + ".pending")
                .put("mime", "application/octet-stream")
                .put("size", 0)
                .put("sha256", "")
                .put("reservedBytes", assets.maxBytes)
                .put("source", "generated")
                .put("runId", run)
                .put("attemptId", attempt)
                .put("sessionId", snapshot.path("assetSessionId").asText())
                .put("storageDate", LocalDate.now(ZoneId.of("Asia/Shanghai")).toString())
                .put("category", category)
                .put("status", "archive_failed")
                .put("archiveError", "ASSET_ARCHIVE_PENDING")
                .put("baseUrl", snapshot.path("baseUrl").asText());
    }

    JsonNode stageSpeech(
            ModelConversations models,
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            ModelSpeechProvider.FileResult speech)
            throws Exception {
        if (speech.audioFile() == null) throw fail(400, "AUDIO_EMPTY");
        var info = ModelMediaFiles.inspect(speech.audioFile(), speech.mime(), assets.maxBytes);
        var meta = metadata(actor, run, attempt, snapshot, "audios", 1);
        checkCategory(meta, info);
        meta.put("mime", info.mime())
                .put("name", speech.name())
                .put("size", Files.size(speech.audioFile()))
                .put("reservedBytes", Files.size(speech.audioFile()))
                .put("sha256", ModelMediaFiles.digest(speech.audioFile()));
        meta.setAll(spoolFile(actor, speech.audioFile()));
        return publishSources(
                models,
                actor,
                run,
                attempt,
                snapshot,
                new ArrayList<>(List.of(meta)),
                speech.usage(),
                speech.evidence());
    }

    JsonNode stageAsync(
            ModelConversations models,
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            ModelAsyncMediaProvider.Status status,
            String secret)
            throws Exception {
        if (status.state() != ModelAsyncMediaProvider.State.SUCCEEDED)
            throw fail(409, "MEDIA_TASK_NOT_SUCCEEDED");
        if (status.assets().size() > 32) throw fail(400, "MEDIA_SOURCE_LIMIT");
        String category = snapshot.path("operation").asText().equals("video") ? "videos" : "images";
        var sources = new ArrayList<ObjectNode>();
        try {
            int i = 0;
            for (var source : status.assets()) {
                var meta = metadata(actor, run, attempt, snapshot, category, ++i);
                if (source.kind().equals("provider-content")) {
                    if (!source.value().equals(status.jobId())
                            || !source.value().matches("[A-Za-z0-9_-]{1,200}")
                            || !snapshot.at("/endpoint/adapter").asText().equals("openai"))
                        throw fail(409, "MEDIA_DOWNLOAD_BINDING_MISMATCH");
                    String template = snapshot.at("/endpoint/statusUrlTemplate").asText();
                    if (template.isBlank()) {
                        if (snapshot.at("/endpoint/addressMode").asText().equals("full-url"))
                            throw fail(400, "MODEL_STATUS_ENDPOINT_REQUIRED");
                        template = snapshot.path("baseUrl").asText().replaceAll("/$", "") + "/videos/{taskId}";
                    }
                    if (template.indexOf("{taskId}") < 0
                            || template.indexOf("{taskId}") != template.lastIndexOf("{taskId}"))
                        throw fail(400, "INVALID_TASK_URL_TEMPLATE");
                    String url = template.replace("{taskId}", status.jobId()).replaceAll("/$", "") + "/content";
                    try (var ignored =
                            new ModelMediaProvider.ClientScope(
                                    ModelMediaProvider.client(
                                            resources, url, snapshot.path("baseUrl").asText(), 600000, false))) {}
                    if (secret != null && !secret.isEmpty() && url.contains(secret))
                        throw fail(403, "MEDIA_DOWNLOAD_BINDING_MISMATCH");
                    meta.putObject("downloadBinding")
                            .put("jobId", status.jobId())
                            .put("url", url)
                            .put("credentialId", snapshot.path("credentialId").asText())
                            .put("credentialVersion", snapshot.path("credentialVersion").asLong())
                            .put("providerId", snapshot.path("providerId").asText());
                } else if (!source.kind().equals("url")) throw fail(400, "MEDIA_SOURCE_INVALID");
                meta.put("providerTaskId", status.jobId());
                meta.setAll(spool(actor, new ModelMediaProvider.ImageSource(source.kind(), source.value())));
                sources.add(meta);
            }
        } catch (Exception e) {
            discardUnpublished(sources);
            throw e;
        }
        var evidence =
                status.evidence().isObject()
                        ? (ObjectNode) status.evidence().deepCopy()
                        : ModelConversations.object();
        if (status.videoSeconds() != null && Double.isFinite(status.videoSeconds()) && status.videoSeconds() >= 0)
            evidence.put("videoSeconds", status.videoSeconds())
                    .put(
                            "videoSecondsSource",
                            snapshot.at("/endpoint/adapter").asText().equals("openai")
                                    ? "response.seconds"
                                    : "response.usage.duration");
        return publishSources(
                models, actor, run, attempt, snapshot, sources, status.usage(), evidence, status.jobId());
    }

    JsonNode publishSources(
            ModelConversations models,
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            List<ObjectNode> sources,
            JsonNode rawUsage,
            JsonNode evidence)
            throws Exception {
        return publishSources(models, actor, run, attempt, snapshot, sources, rawUsage, evidence, null);
    }

    JsonNode publishSources(
            ModelConversations models,
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            List<ObjectNode> sources,
            JsonNode rawUsage,
            JsonNode evidence,
            String expectedJob)
            throws Exception {
        boolean[] publishing = {false};
        try {
            var receipt =
                    resources.db.tx(
                            c -> {
                                resources.writeContext(c, actor);
                                var current = models.row(c, actor, run, true);
                                if (!text(current, "attempt_id").equals(attempt)
                                        || !text(current, "owner_epoch").equals(models.epoch)
                                        || !ModelConversations.ACTIVE.contains(text(current, "status")))
                                    return null;
                                var prior = ModelConversations.parse(text(current, "result_json"));
                                if (expectedJob != null && !expectedJob.equals(prior.at("/async/jobId").asText()))
                                    throw fail(409, "MEDIA_TASK_RECEIPT_MISMATCH");
                                if (prior.path("generationStatus").asText().equals("succeeded")) return prior;
                                assets.session(c, actor, snapshot.path("assetSessionId").asText());
                                long reserved = sources.stream().mapToLong(v -> v.path("reservedBytes").asLong()).sum();
                                if (used(c, actor, null) + reserved > assets.quotaBytes)
                                    throw fail(413, "ASSET_QUOTA_EXCEEDED");
                                ObjectNode out =
                                        prior.isObject()
                                                ? (ObjectNode) prior.deepCopy()
                                                : ModelConversations.object();
                                out.put("generationStatus", "succeeded").put("assetStatus", "archive_failed");
                                out.set("provider", evidence);
                                var artifacts = out.putArray("artifacts");
                                publishing[0] = true;
                                for (var source : sources)
                                    artifacts.add(ModelAssets.publicView(
                                            resources.save(c, actor, ModelAssets.KIND, null, source, null)));
                                var measured =
                                        mergeUsage(ModelConversations.parse(text(current, "usage_json")), rawUsage);
                                if (snapshot.path("operation").asText().equals("video")
                                        && evidence.path("videoSeconds").isNumber()) {
                                    measured.put("videoSeconds", evidence.path("videoSeconds").asText());
                                    measured.set("videoSecondsSource", evidence.path("videoSecondsSource"));
                                }
                                if (Set.of("image", "image-edit").contains(snapshot.path("operation").asText()))
                                    measured.put("images", Integer.toString(sources.size()))
                                            .put("imagesSource", "response.assets.length");
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET result_json=?,usage_json=? WHERE id=?",
                                        Jdbc.document(c, json(out)),
                                        Jdbc.document(c, json(measured)),
                                        run);
                                models.event(
                                        c,
                                        run,
                                        attempt,
                                        "result.updated",
                                        ModelConversations.object()
                                                .put("generationStatus", "succeeded")
                                                .put("artifacts", artifacts.size()));
                                return out;
                            });
            if (!publishing[0]) discardUnpublished(sources);
            return receipt;
        } catch (Exception e) {
            if (!publishing[0]) discardUnpublished(sources);
            throw e;
        }
    }

    long used(Connection c, Accounts.Actor a, String exclude) throws Exception {
        return archiver.used(c, a, exclude);
    }

    JsonNode stage(
            ModelConversations models,
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            ModelMediaProvider.Result result)
            throws Exception {
        return stage(models, actor, run, attempt, snapshot, result, false);
    }

    JsonNode stageSpeech(
            ModelConversations models,
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            ModelSpeechProvider.Result speech)
            throws Exception {
        if (speech.audio() == null || speech.audio().length > assets.maxBytes)
            throw fail(413, "ASSET_TOO_LARGE");
        ModelSpeechProvider.audio(speech.audio(), speech.mime());
        var source =
                new ModelMediaProvider.ImageSource("base64", Base64.getEncoder().encodeToString(speech.audio()));
        return stage(
                models,
                actor,
                run,
                attempt,
                snapshot,
                new ModelMediaProvider.Result(List.of(source), speech.usage(), speech.evidence()),
                true);
    }

    private JsonNode stage(
            ModelConversations models,
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            ModelMediaProvider.Result result,
            boolean audio)
            throws Exception {
        var sources = new ArrayList<ObjectNode>();
        int index = 0;
        try {
            for (var source : result.sources()) {
                var metadata = ModelConversations.object();
                metadata.put("name", (audio ? "speech-" : "image-") + (++index) + ".pending")
                        .put("mime", "application/octet-stream")
                        .put("size", 0)
                        .put("sha256", "")
                        .put("reservedBytes", assets.maxBytes);
                if (source.kind().equals("base64")) {
                    byte[] bytes = Base64.getDecoder().decode(source.value());
                    var info = audio ? audioInfo(bytes) : ModelAssets.image(bytes);
                    metadata.put("mime", info.mime())
                            .put("name", (audio ? "speech-" : "image-") + index + extension(info.mime()))
                            .put("size", bytes.length)
                            .put("sha256", SkillPackagesApi.digest(bytes))
                            .put("reservedBytes", bytes.length);
                    if (info.width() > 0) metadata.put("width", info.width()).put("height", info.height());
                }
                metadata.put("source", "generated")
                        .put("runId", run)
                        .put("attemptId", attempt)
                        .put("sessionId", snapshot.path("assetSessionId").asText())
                        .put("storageDate", LocalDate.now(ZoneId.of("Asia/Shanghai")).toString())
                        .put("category", audio ? "audios" : "images")
                        .put("status", "archive_failed")
                        .put("archiveError", "ASSET_ARCHIVE_PENDING")
                        .put("baseUrl", snapshot.path("baseUrl").asText());
                metadata.setAll(spool(actor, source));
                sources.add(metadata);
            }
        } catch (Exception e) {
            discardUnpublished(sources);
            throw e;
        }
        boolean[] publishing = {false};
        try {
            var committed =
                    resources.db.tx(
                            c -> {
                                resources.writeContext(c, actor);
                                var current = models.row(c, actor, run, true);
                                if (!text(current, "attempt_id").equals(attempt)
                                        || !text(current, "owner_epoch").equals(models.epoch)
                                        || !ModelConversations.ACTIVE.contains(text(current, "status")))
                                    return null;
                                assets.session(c, actor, snapshot.path("assetSessionId").asText());
                                long reserved = sources.stream().mapToLong(n -> n.path("reservedBytes").asLong()).sum();
                                if (used(c, actor, null) + reserved > assets.quotaBytes)
                                    throw fail(413, "ASSET_QUOTA_EXCEEDED");
                                var receipt =
                                        ModelConversations.object()
                                                .put("generationStatus", "succeeded")
                                                .put("assetStatus", "archive_failed");
                                receipt.set("provider", result.evidence());
                                var artifacts = receipt.putArray("artifacts");
                                publishing[0] = true;
                                for (var source : sources)
                                    artifacts.add(ModelAssets.publicView(
                                            resources.save(c, actor, ModelAssets.KIND, null, source, null)));
                                var usage = result.usage() == null ? null : ModelConversations.usage(result.usage());
                                if (usage == null)
                                    usage =
                                            ModelConversations.object()
                                                    .putNull("inputTokens")
                                                    .putNull("outputTokens")
                                                    .putNull("totalTokens")
                                                    .putNull("cacheTokens")
                                                    .putNull("reasoningTokens")
                                                    .putNull("audioSeconds")
                                                    .putNull("videoSeconds")
                                                    .putNull("images")
                                                    .put("totalSource", "unknown")
                                                    .put("source", "response")
                                                    .put("schemaVersion", 1);
                                if (!audio) {
                                    ((ObjectNode) usage).put("images", Integer.toString(result.sources().size()));
                                    ((ObjectNode) usage).put("imagesSource", "response.data.length");
                                }
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET result_json=?,usage_json=? WHERE id=?",
                                        Jdbc.document(c, json(receipt)),
                                        Jdbc.document(c, json(usage)),
                                        run);
                                models.event(
                                        c,
                                        run,
                                        attempt,
                                        "result.updated",
                                        ModelConversations.object()
                                                .put("generationStatus", "succeeded")
                                                .put(audio ? "audios" : "images", result.sources().size()));
                                return receipt;
                            });
            if (committed == null) discardUnpublished(sources);
            return committed;
        } catch (Exception e) {
            if (!publishing[0]) discardUnpublished(sources);
            throw e;
        }
    }

    static ObjectNode mergeUsage(JsonNode previous, JsonNode reported) {
        var out =
                previous != null && previous.isObject()
                        ? (ObjectNode) previous.deepCopy()
                        : (ObjectNode) ModelConversations.usage(ModelConversations.object());
        if (reported != null && reported.isObject()) {
            var fresh = ModelConversations.usage(reported);
            fresh.fields()
                    .forEachRemaining(
                            e -> {
                                if (!e.getKey().equals("raw") && !e.getValue().isNull())
                                    out.set(e.getKey(), e.getValue());
                            });
            ObjectNode raw =
                    out.path("raw").isObject()
                            ? (ObjectNode) out.path("raw").deepCopy()
                            : ModelConversations.object();
            reported.fields()
                    .forEachRemaining(
                            e -> {
                                if (!e.getValue().isNull()) raw.set(e.getKey(), e.getValue());
                            });
            out.set("raw", raw);
            out.put(
                    "totalSource",
                    out.path("totalTokens").isNull() || out.path("totalTokens").isMissingNode()
                            ? "unknown"
                            : "reported");
        }
        return out;
    }

    void discardUnpublished(List<ObjectNode> sources) { spool.discardUnpublished(sources); }

    static ModelAssets.ImageInfo audioInfo(byte[] bytes) { return GeneratedAssetSpool.audioInfo(bytes); }

    static ModelAssets.ImageInfo info(JsonNode resource, byte[] bytes) throws Exception {
        return GeneratedAssetSpool.info(resource, bytes);
    }

    static String extension(String mime) { return GeneratedAssetSpool.extension(mime); }

    JsonNode retry(Accounts.Actor actor, String id) throws Exception { return archiver.retry(actor, id); }

    JsonNode reconcile(Accounts.Actor actor, String id) throws Exception { return archiver.reconcile(actor, id); }

    JsonNode claimed(Connection c, Accounts.Actor actor, String id, String claim) throws Exception {
        return archiver.claimed(c, actor, id, claim);
    }

    void cleanup(JsonNode ready) { spool.cleanup(ready); }

    ArrayNode views(Connection c, Accounts.Actor actor, String run, String attempt, JsonNode result) throws Exception {
        return archiver.views(c, actor, run, attempt, result);
    }

    void refreshRun(Connection c, Accounts.Actor actor, JsonNode asset) throws Exception {
        archiver.refreshRun(c, actor, asset);
    }

    JsonNode enrich(Connection c, Accounts.Actor actor, ObjectNode view) throws Exception {
        return archiver.enrich(c, actor, view);
    }
}
