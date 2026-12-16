package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillPackagesApi;

import okhttp3.Request;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.time.*;
import java.util.*;

/**
 * Confirmed generated outputs survive archive failure; retry only reads the original encrypted
 * source.
 */
final class ModelGeneratedAssets {
    final ModelAssets assets;
    final Resources resources;
    final Path directory;
    final Object[] locks = new Object[64];

    ModelGeneratedAssets(ModelAssets assets, Path directory) throws IOException {
        this.assets = assets;
        resources = assets.resources;
        Path requested = directory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(requested))
            throw new IOException("Generated directory must not be symlink");
        Files.createDirectories(
                requested,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        this.directory = requested.toRealPath();
        Files.setPosixFilePermissions(this.directory, PosixFilePermissions.fromString("rwx------"));
        Arrays.setAll(locks, i -> new Object());
    }

    String scope(Accounts.Actor a, String key) {
        return a.tenantId() + ":" + a.spaceId() + ":" + a.userId() + ":generated-image:" + key;
    }

    Path path(String key) {
        if (!key.matches("[a-f0-9-]{36}\\.cipher")) throw fail(409, "ASSET_SPOOL_INVALID");
        Path file = directory.resolve(key);
        if (Files.isSymbolicLink(file)) throw fail(409, "ASSET_SPOOL_INVALID");
        return file;
    }

    ObjectNode spool(Accounts.Actor a, ModelMediaProvider.ImageSource source) throws Exception {
        String key = id() + ".cipher";
        String original = json(Map.of("kind", source.kind(), "value", source.value()));
        byte[] encrypted =
                resources
                        .encrypt(original, scope(a, key))
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Path temp =
                Files.createTempFile(
                        directory,
                        "pending-",
                        ".part",
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rw-------")));
        try {
            try (var file = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var buffer = java.nio.ByteBuffer.wrap(encrypted);
                while (buffer.hasRemaining()) file.write(buffer);
                file.force(true);
            }
            Files.move(temp, path(key), StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
        return ModelConversations.object()
                .put("spoolKey", key)
                .put("spoolDigest", SkillPackagesApi.digest(encrypted))
                .put("sourceDigest", Passwords.digest(original));
    }

    ModelMediaProvider.ImageSource source(Accounts.Actor a, JsonNode record) throws Exception {
        String key = record.path("spoolKey").asText();
        byte[] encrypted;
        try (var file =
                        Files.newByteChannel(
                                path(key),
                                Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                var stream = Channels.newInputStream(file)) {
            encrypted =
                    stream.readNBytes(
                            (int) Math.min(96L * 1024 * 1024, (long) assets.maxBytes * 2 + 65536)
                                    + 1);
        } catch (Exception e) {
            throw fail(409, "ASSET_SPOOL_UNAVAILABLE");
        }
        if (encrypted.length > Math.min(96L * 1024 * 1024, (long) assets.maxBytes * 2 + 65536)
                || !SkillPackagesApi.digest(encrypted).equals(record.path("spoolDigest").asText()))
            throw fail(409, "ASSET_SPOOL_INVALID");
        try {
            String original =
                    resources.decrypt(
                            new String(encrypted, java.nio.charset.StandardCharsets.UTF_8),
                            scope(a, key));
            if (!Passwords.digest(original).equals(record.path("sourceDigest").asText()))
                throw new IllegalArgumentException();
            var parsed = ConfigurationStore.JSON.readTree(original);
            if (!Set.of("base64", "url", "provider-content").contains(parsed.path("kind").asText())
                    || !parsed.path("value").isTextual()) throw new IllegalArgumentException();
            return new ModelMediaProvider.ImageSource(
                    parsed.path("kind").asText(), parsed.path("value").asText());
        } catch (Exception e) {
            throw fail(409, "ASSET_SPOOL_INVALID");
        }
    }

    ObjectNode spoolFile(Accounts.Actor actor, Path plain) throws Exception {
        String key = id() + ".cipher";
        Path temp =
                Files.createTempFile(
                        directory,
                        "pending-",
                        ".part",
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rw-------")));
        try {
            resources.encryptMedia(scope(actor, key), plain, temp, assets.maxBytes);
            String digest = ModelMediaFiles.digest(temp), source = ModelMediaFiles.digest(plain);
            Files.move(temp, path(key), StandardCopyOption.ATOMIC_MOVE);
            return ModelConversations.object()
                    .put("spoolFormat", "binary-v1")
                    .put("spoolKey", key)
                    .put("spoolDigest", digest)
                    .put("sourceDigest", source);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    ModelAssets.OpenedFile openSourceFile(Accounts.Actor actor, JsonNode record) throws Exception {
        Path file = ModelMediaFiles.temporary();
        boolean retained = false;
        try {
            if (record.path("spoolFormat").asText().equals("binary-v1")) {
                Path encrypted = path(record.path("spoolKey").asText());
                if (!Files.exists(encrypted)) throw fail(409, "ASSET_SPOOL_UNAVAILABLE");
                if (!ModelMediaFiles.digest(encrypted).equals(record.path("spoolDigest").asText()))
                    throw fail(409, "ASSET_SPOOL_INVALID");
                resources.decryptMedia(
                        scope(actor, record.path("spoolKey").asText()),
                        encrypted,
                        file,
                        assets.maxBytes);
                if (!ModelMediaFiles.digest(file).equals(record.path("sourceDigest").asText()))
                    throw fail(409, "ASSET_SPOOL_INVALID");
            } else {
                var source = source(actor, record);
                if (source.kind().equals("base64")) {
                    try (var in =
                            Base64.getDecoder()
                                    .wrap(
                                            new ByteArrayInputStream(
                                                    source.value()
                                                            .getBytes(
                                                                    java.nio.charset
                                                                            .StandardCharsets
                                                                            .US_ASCII)))) {
                        ModelMediaFiles.copy(in, file, assets.maxBytes);
                    }
                } else downloadFile(actor, record, source, file);
            }
            retained = true;
            return new ModelAssets.OpenedFile(ModelAssets.publicView(record), file);
        } finally {
            if (!retained) Files.deleteIfExists(file);
        }
    }

    void downloadFile(
            Accounts.Actor actor, JsonNode record, ModelMediaProvider.ImageSource source, Path file)
            throws Exception {
        boolean authenticated = source.kind().equals("provider-content");
        String url = source.value(), secret = null;
        if (authenticated) {
            var binding = record.path("downloadBinding");
            if (!source.value().equals(binding.path("jobId").asText()))
                throw fail(409, "MEDIA_DOWNLOAD_BINDING_MISMATCH");
            url = binding.path("url").asText();
            secret =
                    resources.db.read(
                            c -> {
                                String cid = binding.path("credentialId").asText();
                                var current =
                                        resources.get(c, actor, "credential", cid, null, false);
                                if (!current.path("enabled").asBoolean()
                                        || current.path("revoked").asBoolean())
                                    throw fail(403, "CREDENTIAL_UNAVAILABLE");
                                var fixed =
                                        resources.get(
                                                c,
                                                actor,
                                                "credential",
                                                cid,
                                                binding.path("credentialVersion").asLong(),
                                                false);
                                if (!fixed.path("providerId").equals(binding.path("providerId"))
                                        || !fixed.path("enabled").asBoolean()
                                        || fixed.path("revoked").asBoolean())
                                    throw fail(403, "CREDENTIAL_UNAVAILABLE");
                                return resources.modelSecret(actor, fixed, binding.path("providerId").asText());
                            });
            if (url.contains(secret)) throw fail(403, "MEDIA_DOWNLOAD_BINDING_MISMATCH");
        }
        var client =
                ModelMediaProvider.client(
                        resources, url, record.path("baseUrl").asText(), 600000, !authenticated);
        try {
            var request =
                    new Request.Builder()
                            .url(url)
                            .header("Accept", "application/octet-stream,image/*,audio/*,video/*")
                            .get();
            if (authenticated) request.header("Authorization", "Bearer " + secret);
            try (var response = client.newCall(request.build()).execute()) {
                if (!response.isSuccessful() || response.body() == null)
                    throw fail(503, "IMAGE_SOURCE_UNAVAILABLE");
                long expected = response.body().contentLength();
                if (expected > assets.maxBytes) throw fail(413, "ASSET_TOO_LARGE");
                long count =
                        ModelMediaFiles.copy(response.body().byteStream(), file, assets.maxBytes);
                if (count == 0 || expected >= 0 && count != expected)
                    throw fail(409, "ASSET_SOURCE_INCOMPLETE");
                var info =
                        ModelMediaFiles.inspect(
                                file,
                                response.header("Content-Type", "application/octet-stream"),
                                assets.maxBytes);
                checkCategory(record, info);
            }
        } finally {
            ModelMediaProvider.close(client);
        }
    }

    static void checkCategory(JsonNode record, ModelAssets.ImageInfo info) {
        String category = record.path("category").asText();
        if (!(category.equals("images") && info.mime().startsWith("image/")
                || category.equals("audios") && info.mime().startsWith("audio/")
                || category.equals("videos") && info.mime().startsWith("video/")))
            throw fail(400, "ASSET_MIME_MISMATCH");
    }

    ObjectNode metadata(
            Accounts.Actor actor,
            String run,
            String attempt,
            JsonNode snapshot,
            String category,
            int index) {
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
                        template =
                                snapshot.path("baseUrl").asText().replaceAll("/$", "")
                                        + "/videos/{taskId}";
                    }
                    if (template.indexOf("{taskId}") < 0
                            || template.indexOf("{taskId}") != template.lastIndexOf("{taskId}"))
                        throw fail(400, "INVALID_TASK_URL_TEMPLATE");
                    String url =
                            template.replace("{taskId}", status.jobId()).replaceAll("/$", "")
                                    + "/content";
                    try (var ignored =
                            new ModelMediaProvider.ClientScope(
                                    ModelMediaProvider.client(
                                            resources,
                                            url,
                                            snapshot.path("baseUrl").asText(),
                                            600000,
                                            false))) {}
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
                meta.setAll(
                        spool(
                                actor,
                                new ModelMediaProvider.ImageSource(source.kind(), source.value())));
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
        if (status.videoSeconds() != null
                && Double.isFinite(status.videoSeconds())
                && status.videoSeconds() >= 0)
            evidence.put("videoSeconds", status.videoSeconds())
                    .put(
                            "videoSecondsSource",
                            snapshot.at("/endpoint/adapter").asText().equals("openai")
                                    ? "response.seconds"
                                    : "response.usage.duration");
        return publishSources(
                models,
                actor,
                run,
                attempt,
                snapshot,
                sources,
                status.usage(),
                evidence,
                status.jobId());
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
        return publishSources(
                models, actor, run, attempt, snapshot, sources, rawUsage, evidence, null);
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
                                        || !ModelConversations.ACTIVE.contains(
                                                text(current, "status"))) return null;
                                var prior = ModelConversations.parse(text(current, "result_json"));
                                if (expectedJob != null
                                        && !expectedJob.equals(prior.at("/async/jobId").asText()))
                                    throw fail(409, "MEDIA_TASK_RECEIPT_MISMATCH");
                                if (prior.path("generationStatus").asText().equals("succeeded"))
                                    return prior;
                                assets.session(c, actor, snapshot.path("assetSessionId").asText());
                                long reserved =
                                        sources.stream()
                                                .mapToLong(v -> v.path("reservedBytes").asLong())
                                                .sum();
                                if (used(c, actor, null) + reserved > assets.quotaBytes)
                                    throw fail(413, "ASSET_QUOTA_EXCEEDED");
                                ObjectNode out =
                                        prior.isObject()
                                                ? (ObjectNode) prior.deepCopy()
                                                : ModelConversations.object();
                                out.put("generationStatus", "succeeded")
                                        .put("assetStatus", "archive_failed");
                                out.set("provider", evidence);
                                var artifacts = out.putArray("artifacts");
                                publishing[0] = true;
                                for (var source : sources)
                                    artifacts.add(
                                            ModelAssets.publicView(
                                                    resources.save(
                                                            c,
                                                            actor,
                                                            ModelAssets.KIND,
                                                            null,
                                                            source,
                                                            null)));
                                var measured =
                                        mergeUsage(
                                                ModelConversations.parse(
                                                        text(current, "usage_json")),
                                                rawUsage);
                                if (snapshot.path("operation").asText().equals("video")
                                        && evidence.path("videoSeconds").isNumber()) {
                                    measured.put(
                                            "videoSeconds", evidence.path("videoSeconds").asText());
                                    measured.set(
                                            "videoSecondsSource",
                                            evidence.path("videoSecondsSource"));
                                }
                                if (Set.of("image", "image-edit")
                                        .contains(snapshot.path("operation").asText()))
                                    measured.put("images", Integer.toString(sources.size()))
                                            .put("imagesSource", "response.assets.length");
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET result_json=?,usage_json=?"
                                                + " WHERE id=?",
                                        io.agentstudio.platform.persistence.Jdbc.document(c,json(out)),
                                        io.agentstudio.platform.persistence.Jdbc.document(c,json(measured)),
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
        long used = 0;
        for (var row :
                rows(
                        c,
                        "SELECT r.id,v.body_json FROM studio_res_item_view r JOIN"
                                + " studio_res_version_view v ON v.resource_id=r.id AND"
                                + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=? AND"
                                + " r.space_id=? AND r.owner_id=? AND r.deleted=FALSE",
                        ModelAssets.KIND,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId()))
            if (!text(row, "id").equals(exclude)) {
                var body = ConfigurationStore.JSON.readTree(text(row, "body_json"));
                if (!body.path("status").asText().equals("upload_failed"))
                    used +=
                            body.has("reservedBytes")
                                    ? body.path("reservedBytes").asLong()
                                    : body.path("size").asLong();
            }
        return used;
    }

    /** Files precede the atomic DB receipt. A fenced attempt never publishes its late images. */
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
                new ModelMediaProvider.ImageSource(
                        "base64", Base64.getEncoder().encodeToString(speech.audio()));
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
                            .put(
                                    "name",
                                    (audio ? "speech-" : "image-") + index + extension(info.mime()))
                            .put("size", bytes.length)
                            .put("sha256", SkillPackagesApi.digest(bytes))
                            .put("reservedBytes", bytes.length);
                    if (info.width() > 0)
                        metadata.put("width", info.width()).put("height", info.height());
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
                                        || !ModelConversations.ACTIVE.contains(
                                                text(current, "status"))) return null;
                                assets.session(c, actor, snapshot.path("assetSessionId").asText());
                                long reserved =
                                        sources.stream()
                                                .mapToLong(n -> n.path("reservedBytes").asLong())
                                                .sum();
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
                                    artifacts.add(
                                            ModelAssets.publicView(
                                                    resources.save(
                                                            c,
                                                            actor,
                                                            ModelAssets.KIND,
                                                            null,
                                                            source,
                                                            null)));
                                var usage =
                                        result.usage() == null
                                                ? null
                                                : ModelConversations.usage(result.usage());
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
                                    ((ObjectNode) usage)
                                            .put(
                                                    "images",
                                                    Integer.toString(result.sources().size()));
                                    ((ObjectNode) usage)
                                            .put("imagesSource", "response.data.length");
                                }
                                update(
                                        c,
                                        "UPDATE studio_model_run_view SET result_json=?,usage_json=?"
                                                + " WHERE id=?",
                                        io.agentstudio.platform.persistence.Jdbc.document(c,json(receipt)),
                                        io.agentstudio.platform.persistence.Jdbc.document(c,json(usage)),
                                        run);
                                models.event(
                                        c,
                                        run,
                                        attempt,
                                        "result.updated",
                                        ModelConversations.object()
                                                .put("generationStatus", "succeeded")
                                                .put(
                                                        audio ? "audios" : "images",
                                                        result.sources().size()));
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

    // No DB resource write has been attempted in these paths; an ambiguous commit retains its
    // files.
    void discardUnpublished(List<ObjectNode> sources) {
        for (var source : sources)
            try {
                Files.deleteIfExists(path(source.path("spoolKey").asText()));
            } catch (Exception e) {
                java.util.logging.Logger.getLogger(ModelGeneratedAssets.class.getName())
                        .warning("generated.spool.cleanup_pending");
            }
    }

    static ModelAssets.ImageInfo audioInfo(byte[] bytes) {
        var format = ModelSpeechProvider.audio(bytes, "application/octet-stream");
        return new ModelAssets.ImageInfo(format.mime(), 0, 0);
    }

    static ModelAssets.ImageInfo info(JsonNode resource, byte[] bytes) throws Exception {
        return resource.path("category").asText().equals("audios")
                ? audioInfo(bytes)
                : ModelAssets.image(bytes);
    }

    static String extension(String mime) {
        return switch (mime) {
            case "image/jpeg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "image/png" -> ".png";
            case "audio/mpeg" -> ".mp3";
            case "audio/wav" -> ".wav";
            case "audio/aac" -> ".aac";
            case "audio/flac" -> ".flac";
            case "audio/ogg" -> ".opus";
            case "video/mp4" -> ".mp4";
            case "video/webm" -> ".webm";
            default -> throw fail(415, "ASSET_FORMAT_UNSUPPORTED");
        };
    }

    JsonNode retry(Accounts.Actor actor, String id) throws Exception {
        synchronized (locks[Math.floorMod(id.hashCode(), locks.length)]) {
            var original = resources.db.read(c -> assets.record(c, actor, id, null, false));
            if (!original.path("source").asText().equals("generated"))
                throw fail(409, "ASSET_REUPLOAD_REQUIRED");
            if (original.path("status").asText().equals("ready")) {
                resources.db.tx(
                        c -> {
                            resources.writeContext(c, actor);
                            refreshRun(c, actor, original);
                            return null;
                        });
                cleanup(original);
                return ModelAssets.publicView(original);
            }
            String claim = Jdbc.id();
            var claimed =
                    resources.db.tx(
                            c -> {
                                resources.writeContext(c, actor);
                                var current =
                                        resources.get(c, actor, ModelAssets.KIND, id, null, true);
                                assets.session(c, actor, current.path("sessionId").asText());
                                if (!current.path("source").asText().equals("generated"))
                                    throw fail(403, "ASSET_SOURCE_MISMATCH");
                                var owner =
                                        one(
                                                c,
                                                "SELECT id FROM studio_model_run_view WHERE id=? AND"
                                                    + " tenant_id=? AND space_id=? AND user_id=?",
                                                current.path("runId").asText(),
                                                actor.tenantId(),
                                                actor.spaceId(),
                                                actor.userId());
                                if (owner == null) throw fail(404, "MODEL_RUN_NOT_FOUND");
                                if (current.path("status").asText().equals("archiving")
                                        && System.currentTimeMillis()
                                                        - current.path("archiveStartedAt").asLong()
                                                < 60000)
                                    throw fail(409, "ASSET_ARCHIVE_IN_PROGRESS");
                                if (!Set.of("archive_failed", "archiving")
                                        .contains(current.path("status").asText()))
                                    throw fail(409, "ASSET_ARCHIVE_NOT_APPLICABLE");
                                var body = (ObjectNode) current.deepCopy();
                                Resources.strip(body);
                                body.put("status", "archiving")
                                        .put("archiveAttemptId", claim)
                                        .put("archiveStartedAt", System.currentTimeMillis());
                                return resources.save(
                                        c,
                                        actor,
                                        ModelAssets.KIND,
                                        id,
                                        body,
                                        current.path("revision").asLong());
                            });
            try (var opened = openSourceFile(actor, claimed)) {
                Path file = opened.path();
                long size = ModelMediaFiles.size(file, assets.maxBytes);
                var info =
                        ModelMediaFiles.inspect(file, "application/octet-stream", assets.maxBytes);
                checkCategory(claimed, info);
                String hash = ModelMediaFiles.digest(file);
                if (!claimed.path("sha256").asText().isBlank()
                        && !hash.equals(claimed.path("sha256").asText()))
                    throw fail(409, "ASSET_HASH_MISMATCH");
                ObjectNode newSource =
                        !claimed.path("spoolFormat").asText().equals("binary-v1")
                                ? spoolFile(actor, file)
                                : null;
                String oldSpool = claimed.path("spoolKey").asText();
                boolean[] saving = {false};
                JsonNode prepared;
                try {
                    prepared =
                            resources.db.tx(
                                    c -> {
                                        var current = claimed(c, actor, id, claim);
                                        if (used(c, actor, id) + size > assets.quotaBytes)
                                            throw fail(413, "ASSET_QUOTA_EXCEEDED");
                                        var body = (ObjectNode) current.deepCopy();
                                        Resources.strip(body);
                                        if (newSource != null) body.setAll(newSource);
                                        body.put("mime", info.mime())
                                                .put(
                                                        "name",
                                                        current.path("name")
                                                                .asText()
                                                                .replaceFirst(
                                                                        "\\.[^.]*$",
                                                                        extension(info.mime())))
                                                .put("size", size)
                                                .put("reservedBytes", size)
                                                .put("sha256", hash)
                                                .put(
                                                        "objectKey",
                                                        "model-assets/"
                                                                + actor.tenantId()
                                                                + "/"
                                                                + actor.spaceId()
                                                                + "/"
                                                                + actor.userId()
                                                                + "/"
                                                                + current.path("sessionId").asText()
                                                                + "/"
                                                                + hash);
                                        if (info.width() > 0)
                                            body.put("width", info.width())
                                                    .put("height", info.height());
                                        saving[0] = true;
                                        return resources.save(
                                                c,
                                                actor,
                                                ModelAssets.KIND,
                                                id,
                                                body,
                                                current.path("revision").asLong());
                                    });
                } catch (Exception e) {
                    if (newSource != null && !saving[0])
                        Files.deleteIfExists(path(newSource.path("spoolKey").asText()));
                    throw e;
                }
                if (newSource != null)
                    try {
                        Files.deleteIfExists(path(oldSpool));
                    } catch (IOException ignored) {
                    }
                if (assets.blobs == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
                assets.blobs.putFile(prepared.path("objectKey").asText(), file, info.mime());
                try (var verified = assets.readFile(actor, prepared)) {
                    if (Files.size(verified.path()) != size
                            || !ModelMediaFiles.digest(verified.path()).equals(hash))
                        throw fail(409, "ASSET_ARCHIVE_MISMATCH");
                }
                var ready =
                        resources.db.tx(
                                c -> {
                                    var current = claimed(c, actor, id, claim);
                                    var body = (ObjectNode) current.deepCopy();
                                    Resources.strip(body);
                                    body.put("status", "ready");
                                    body.remove("archiveError");
                                    var saved =
                                            resources.save(
                                                    c,
                                                    actor,
                                                    ModelAssets.KIND,
                                                    id,
                                                    body,
                                                    current.path("revision").asLong());
                                    refreshRun(c, actor, saved);
                                    return saved;
                                });
                cleanup(ready);
                return ModelAssets.publicView(ready);
            } catch (Exception failure) {
                try {
                    resources.db.tx(
                            c -> {
                                var current = claimed(c, actor, id, claim);
                                var body = (ObjectNode) current.deepCopy();
                                Resources.strip(body);
                                body.put("status", "archive_failed")
                                        .put(
                                                "archiveError",
                                                failure instanceof ConfigurationStore.Failure f
                                                        ? f.getMessage()
                                                        : "ASSET_ARCHIVE_UNAVAILABLE");
                                resources.save(
                                        c,
                                        actor,
                                        ModelAssets.KIND,
                                        id,
                                        body,
                                        current.path("revision").asLong());
                                return null;
                            });
                } catch (Exception ignored) {
                }
                if (failure instanceof ConfigurationStore.Failure f) throw f;
                throw fail(503, "ASSET_ARCHIVE_UNAVAILABLE");
            }
        }
    }

    JsonNode reconcile(Accounts.Actor actor, String id) throws Exception {
        synchronized (locks[Math.floorMod(id.hashCode(), locks.length)]) {
            var current = resources.db.read(c -> assets.record(c, actor, id, null, false));
            if (current.path("status").asText().equals("ready"))
                return ModelAssets.publicView(current);
            if (!current.path("status").asText().equals("archive_failed"))
                throw fail(409, "ASSET_ARCHIVE_IN_PROGRESS");
            if (!current.has("objectKey") || current.path("sha256").asText().isBlank())
                return ModelAssets.publicView(current);
            try (var verified = assets.readFile(actor, current)) {}
            var ready =
                    resources.db.tx(
                            c -> {
                                resources.writeContext(c, actor);
                                var latest = assets.record(c, actor, id, null, false);
                                if (!latest.path("revision").equals(current.path("revision")))
                                    throw fail(409, "ASSET_STATE_CHANGED");
                                var body = (ObjectNode) latest.deepCopy();
                                Resources.strip(body);
                                body.put("status", "ready");
                                body.remove("archiveError");
                                var saved =
                                        resources.save(
                                                c,
                                                actor,
                                                ModelAssets.KIND,
                                                id,
                                                body,
                                                latest.path("revision").asLong());
                                refreshRun(c, actor, saved);
                                return saved;
                            });
            cleanup(ready);
            return ModelAssets.publicView(ready);
        }
    }

    JsonNode claimed(Connection c, Accounts.Actor actor, String id, String claim) throws Exception {
        resources.writeContext(c, actor);
        var current = resources.get(c, actor, ModelAssets.KIND, id, null, true);
        if (!current.path("status").asText().equals("archiving")
                || !current.path("archiveAttemptId").asText().equals(claim))
            throw fail(409, "ASSET_ARCHIVE_STATE_CHANGED");
        return current;
    }

    void cleanup(JsonNode ready) {
        try {
            Files.deleteIfExists(path(ready.path("spoolKey").asText()));
        } catch (Exception e) {
            java.util.logging.Logger.getLogger(ModelGeneratedAssets.class.getName())
                    .warning(
                            "generated.spool.cleanup_pending assetId=" + ready.path("id").asText());
        }
    }

    ArrayNode views(Connection c, Accounts.Actor actor, String run, String attempt, JsonNode result)
            throws Exception {
        var out = ConfigurationStore.JSON.createArrayNode();
        if (!result.path("artifacts").isArray() || result.path("artifacts").size() > 32) return out;
        var ids = new ArrayList<String>();
        result.path("artifacts").forEach(v -> ids.add(v.path("id").asText()));
        if (ids.isEmpty()) return out;
        var args =
                new ArrayList<Object>(
                        List.of(
                                ModelAssets.KIND,
                                actor.tenantId(),
                                actor.spaceId(),
                                actor.userId()));
        args.addAll(ids);
        var found = new HashMap<String, JsonNode>();
        for (var row :
                rows(
                        c,
                        "SELECT r.id,r.revision,v.body_json FROM studio_res_item_view r JOIN"
                                + " studio_res_version_view v ON v.resource_id=r.id AND"
                                + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=? AND"
                                + " r.space_id=? AND r.owner_id=? AND r.deleted=FALSE AND r.id IN ("
                                + String.join(",", Collections.nCopies(ids.size(), "?"))
                                + ")",
                        args.toArray())) {
            var body = (ObjectNode) ConfigurationStore.JSON.readTree(text(row, "body_json"));
            if (body.path("runId").asText().equals(run)
                    && body.path("attemptId").asText().equals(attempt)) {
                body.put("id", text(row, "id")).put("revision", number(row, "revision"));
                found.put(text(row, "id"), ModelAssets.publicView(body));
            }
        }
        for (String id : ids) if (found.containsKey(id)) out.add(found.get(id));
        return out;
    }

    void refreshRun(Connection c, Accounts.Actor actor, JsonNode asset) throws Exception {
        String run = asset.path("runId").asText(), attempt = asset.path("attemptId").asText();
        var current =
                one(
                        c,
                        "SELECT"
                            + " id,tenant_id,space_id,user_id,conversation_id,turn_id,side,status,attempt_id,snapshot_json,previous_attempts_json,request_json,output_text,result_json,usage_json,error_code,event_seq,owner_epoch,created_at,ended_at"
                            + " FROM studio_model_run_view WHERE id=? AND tenant_id=? AND space_id=?"
                            + " AND user_id=? FOR UPDATE",
                        run,
                        actor.tenantId(),
                        actor.spaceId(),
                        actor.userId());
        if (current == null
                || !text(current, "attempt_id").equals(attempt)
                || !text(current, "status").equals("succeeded")) return;
        var result = (ObjectNode) ModelConversations.parse(text(current, "result_json"));
        var images = views(c, actor, run, attempt, result);
        boolean ready = !images.isEmpty();
        for (var image : images) ready &= image.path("status").asText().equals("ready");
        if (ready) {
            result.put("assetStatus", "ready");
            result.set("artifacts", images);
            update(
                    c,
                    "UPDATE studio_model_run_view SET result_json=?,error_code=CASE WHEN error_code"
                        + " IN ('IMAGE_ARCHIVE_FAILED','AUDIO_ARCHIVE_FAILED','VIDEO_ARCHIVE_FAILED')"
                        + " THEN NULL ELSE error_code END WHERE id=? AND attempt_id=?",
                    io.agentstudio.platform.persistence.Jdbc.document(c,json(result)),
                    run,
                    attempt);
        }
    }

    JsonNode enrich(Connection c, Accounts.Actor actor, ObjectNode view) throws Exception {
        if (!Set.of("image", "image-edit", "tts", "video")
                .contains(view.at("/snapshot/operation").asText())) return view;
        var images =
                views(
                        c,
                        actor,
                        view.path("id").asText(),
                        view.path("attemptId").asText(),
                        view.path("result"));
        view.set("artifacts", images);
        return view;
    }
}
