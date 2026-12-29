package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.PrivateFiles;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillPackagesApi;

import okhttp3.Request;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Manages encrypted local spool files and authenticated provider downloads for generated assets. */
final class GeneratedAssetSpool {
    private final ModelAssets assets;
    private final Resources resources;
    final Path directory;

    GeneratedAssetSpool(ModelAssets assets, Path directory) throws IOException {
        this.assets = assets;
        this.resources = assets.resources;
        Path requested = directory.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(requested))
            throw new IOException("Generated directory must not be symlink");
        if (requested.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            var mode = PosixFilePermissions.fromString("rwx------");
            Files.createDirectories(requested, PosixFilePermissions.asFileAttribute(mode));
            Files.setPosixFilePermissions(requested, mode);
        } else if (!Files.exists(requested, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(requested.getParent());
            PrivateFiles.createDirectory(requested);
        }
        PrivateFiles.requireDirectory(requested);
        this.directory = requested.toRealPath();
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
        byte[] encrypted = resources.encrypt(original, scope(a, key)).getBytes(StandardCharsets.UTF_8);
        Path temp = PrivateFiles.temporaryFile(directory, "pending-", ".part");
        try {
            try (var file = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                var buffer = ByteBuffer.wrap(encrypted);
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
        try (var file = Files.newByteChannel(path(key), Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                var stream = Channels.newInputStream(file)) {
            encrypted =
                    stream.readNBytes((int) Math.min(96L * 1024 * 1024, (long) assets.maxBytes * 2 + 65536) + 1);
        } catch (Exception e) {
            throw fail(409, "ASSET_SPOOL_UNAVAILABLE");
        }
        if (encrypted.length > Math.min(96L * 1024 * 1024, (long) assets.maxBytes * 2 + 65536)
                || !SkillPackagesApi.digest(encrypted).equals(record.path("spoolDigest").asText()))
            throw fail(409, "ASSET_SPOOL_INVALID");
        try {
            String original = resources.decrypt(new String(encrypted, StandardCharsets.UTF_8), scope(a, key));
            if (!Passwords.digest(original).equals(record.path("sourceDigest").asText()))
                throw new IllegalArgumentException();
            var parsed = ConfigurationStore.JSON.readTree(original);
            if (!Set.of("base64", "url", "provider-content").contains(parsed.path("kind").asText())
                    || !parsed.path("value").isTextual()) throw new IllegalArgumentException();
            return new ModelMediaProvider.ImageSource(parsed.path("kind").asText(), parsed.path("value").asText());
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
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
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
                        scope(actor, record.path("spoolKey").asText()), encrypted, file, assets.maxBytes);
                if (!ModelMediaFiles.digest(file).equals(record.path("sourceDigest").asText()))
                    throw fail(409, "ASSET_SPOOL_INVALID");
            } else {
                var source = source(actor, record);
                if (source.kind().equals("base64")) {
                    try (var in =
                            Base64.getDecoder()
                                    .wrap(new ByteArrayInputStream(source.value().getBytes(StandardCharsets.US_ASCII)))) {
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

    void downloadFile(Accounts.Actor actor, JsonNode record, ModelMediaProvider.ImageSource source, Path file)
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
                                var current = resources.get(c, actor, "credential", cid, null, false);
                                if (!current.path("enabled").asBoolean() || current.path("revoked").asBoolean())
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
                long count = ModelMediaFiles.copy(response.body().byteStream(), file, assets.maxBytes);
                if (count == 0 || expected >= 0 && count != expected)
                    throw fail(409, "ASSET_SOURCE_INCOMPLETE");
                var info =
                        ModelMediaFiles.inspect(
                                file, response.header("Content-Type", "application/octet-stream"), assets.maxBytes);
                checkCategory(record, info);
            }
        } finally {
            ModelMediaProvider.close(client);
        }
    }

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(GeneratedAssetSpool.class);

    void discardUnpublished(List<ObjectNode> sources) {
        for (var source : sources)
            try {
                Files.deleteIfExists(path(source.path("spoolKey").asText()));
            } catch (Exception e) {
                LOG.warn("generated.spool.cleanup_pending");
            }
    }

    void cleanup(JsonNode ready) {
        try {
            Files.deleteIfExists(path(ready.path("spoolKey").asText()));
        } catch (Exception e) {
            LOG.warn("generated.spool.cleanup_pending assetId={}", ready.path("id").asText());
        }
    }

    static void checkCategory(JsonNode record, ModelAssets.ImageInfo info) {
        String category = record.path("category").asText();
        if (!(category.equals("images") && info.mime().startsWith("image/")
                || category.equals("audios") && info.mime().startsWith("audio/")
                || category.equals("videos") && info.mime().startsWith("video/")))
            throw fail(400, "ASSET_MIME_MISMATCH");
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
}
