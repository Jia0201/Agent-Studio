package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;
import io.minio.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

/** Private model input media. Metadata is MySQL-owned; immutable bytes live in MinIO. */
public final class ModelAssets {
    static final String KIND = "model-asset";

    public interface Blobs {
        void put(String key, byte[] bytes, String mime) throws Exception;

        byte[] get(String key) throws Exception;

        // Compatibility defaults are for small fixtures. The production MinIO implementation
        // overrides both.
        default void putFile(String key, Path file, String mime) throws Exception {
            if (Files.size(file) > 32L * 1024 * 1024)
                throw fail(503, "STREAMING_BLOB_STORE_REQUIRED");
            put(key, Files.readAllBytes(file), mime);
        }

        default void getToFile(String key, Path target, long maxBytes) throws Exception {
            byte[] bytes = get(key);
            if (bytes.length > maxBytes) throw fail(413, "ASSET_TOO_LARGE");
            Files.write(target, bytes);
        }

        default InputStream openRange(String key, long offset, long length, long expectedSize)
                throws Exception {
            byte[] bytes = get(key);
            if (bytes.length != expectedSize) throw fail(409, "ASSET_HASH_MISMATCH");
            return new ByteArrayInputStream(bytes, (int) offset, (int) length);
        }
    }

    final Resources resources;
    final Blobs blobs;
    final int maxBytes;
    final long quotaBytes;
    final ModelGeneratedAssets generated;

    ModelAssets(Resources resources, Blobs blobs, int maxBytes, long quotaBytes) {
        this(resources, blobs, maxBytes, quotaBytes, null);
    }

    public ModelAssets(
            Resources resources, Blobs blobs, int maxBytes, long quotaBytes, Path generatedSpool) {
        if (maxBytes < 1024 || maxBytes > 1024 * 1024 * 1024 || quotaBytes < 1024)
            throw new IllegalArgumentException("Invalid media storage limits");
        this.resources = resources;
        this.blobs = blobs;
        this.maxBytes = maxBytes;
        this.quotaBytes = quotaBytes;
        try {
            generated =
                    generatedSpool == null ? null : new ModelGeneratedAssets(this, generatedSpool);
        } catch (IOException e) {
            throw new UncheckedIOException("Generated asset spool unavailable", e);
        }
    }

    public static Blobs minio(
            String endpoint, String user, String password, String bucket, int maxBytes) {
        var client =
                MinioClient.builder()
                        .endpoint(endpoint)
                        .credentials(user, password)
                        .region("us-east-1")
                        .httpClient(
                                new okhttp3.OkHttpClient.Builder()
                                        .connectTimeout(5, TimeUnit.SECONDS)
                                        .callTimeout(600, TimeUnit.SECONDS)
                                        .retryOnConnectionFailure(false)
                                        .build())
                        .build();
        return new Blobs() {
            public void put(String key, byte[] bytes, String mime) throws Exception {
                client.putObject(
                        PutObjectArgs.builder().bucket(bucket).object(key).stream(
                                        new ByteArrayInputStream(bytes), bytes.length, -1)
                                .contentType(mime)
                                .build());
            }

            public byte[] get(String key) throws Exception {
                try (var in =
                        client.getObject(
                                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                    var bytes = in.readNBytes(Math.min(maxBytes, 32 * 1024 * 1024) + 1);
                    if (bytes.length > Math.min(maxBytes, 32 * 1024 * 1024))
                        throw fail(413, "ASSET_IN_MEMORY_LIMIT");
                    return bytes;
                }
            }

            public void putFile(String key, Path file, String mime) throws Exception {
                try (var in = Files.newInputStream(file)) {
                    client.putObject(
                            PutObjectArgs.builder().bucket(bucket).object(key).stream(
                                            in, Files.size(file), 8 * 1024 * 1024)
                                    .contentType(mime)
                                    .build());
                }
            }

            public void getToFile(String key, Path target, long limit) throws Exception {
                try (var in =
                        client.getObject(
                                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                    ModelMediaFiles.copy(in, target, Math.min(limit, maxBytes));
                }
            }

            public InputStream openRange(String key, long offset, long length, long expectedSize)
                    throws Exception {
                var stat =
                        client.statObject(
                                StatObjectArgs.builder().bucket(bucket).object(key).build());
                if (stat.size() != expectedSize) throw fail(409, "ASSET_HASH_MISMATCH");
                return client.getObject(
                        GetObjectArgs.builder()
                                .bucket(bucket)
                                .object(key)
                                .offset(offset)
                                .length(length)
                                .build());
            }
        };
    }

    void access(Connection c, Accounts.Actor a) throws Exception {
        var member = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=?", a.userId(), a.spaceId());
        if (member == null || !text(member, "tenant_id").equals(a.tenantId()))
            throw fail(403, "WORKSPACE_FORBIDDEN");
    }

    void session(Connection c, Accounts.Actor a, String session) throws Exception {
        RequestFields.uuid(session);
        access(c, a);
        if (one(
                        c,
                        "SELECT id FROM studio_model_asset_session_view WHERE id=? AND tenant_id=?"
                                + " AND space_id=? AND user_id=?",
                        session,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId())
                == null) throw fail(404, "ASSET_SESSION_NOT_FOUND");
    }

    static ObjectNode publicView(JsonNode resource) {
        var out = ConfigurationStore.JSON.createObjectNode();
        for (String key :
                List.of(
                        "id",
                        "versionId",
                        "name",
                        "mime",
                        "size",
                        "sha256",
                        "status",
                        "sessionId",
                        "storageDate",
                        "category",
                        "parentAssetId",
                        "createdAt",
                        "revision",
                        "runId",
                        "attemptId",
                        "source",
                        "archiveError",
                        "width",
                        "height")) if (resource.has(key)) out.set(key, resource.get(key));
        return out;
    }

    JsonNode record(Connection c, Accounts.Actor a, String id, Long revision, boolean allowDeleted)
            throws Exception {
        RequestFields.uuid(id);
        var value = resources.get(c, a, KIND, id, revision, false);
        session(c, a, value.path("sessionId").asText());
        if (!allowDeleted && value.path("status").asText().equals("deleted"))
            throw fail(404, "ASSET_NOT_FOUND");
        return value;
    }

    List<JsonNode> list(Accounts.Actor a, String session, String date) throws Exception {
        if (date != null) {
            try {
                LocalDate.parse(date);
            } catch (Exception e) {
                throw fail(400, "INVALID_STORAGE_DATE");
            }
        }
        return resources.db.read(
                c -> {
                    session(c, a, session);
                    var out = new ArrayList<JsonNode>();
                    for (var row :
                            rows(
                                    c,
                                    "SELECT r.id,r.revision,v.body_json FROM studio_res_item_view r"
                                        + " JOIN studio_res_version_view v ON v.resource_id=r.id"
                                        + " AND v.revision=r.revision WHERE r.kind=? AND"
                                        + " r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND"
                                        + " r.deleted=FALSE ORDER BY r.created_at DESC",
                                    KIND,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId())) {
                        var b =
                                (ObjectNode)
                                        ConfigurationStore.JSON.readTree(text(row, "body_json"));
                        if (b.path("sessionId").asText().equals(session)
                                && !b.path("status").asText().equals("deleted")
                                && (date == null || date.equals(b.path("storageDate").asText()))) {
                            b.put("id", text(row, "id")).put("revision", number(row, "revision"));
                            out.add(publicView(b));
                        }
                    }
                    return out;
                });
    }

    static String filename(String name) {
        if (name == null
                || name.isBlank()
                || name.length() > 160
                || name.equals(".")
                || name.equals("..")
                || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0
                || name.chars().anyMatch(c -> c < 32 || c == 127))
            throw fail(400, "INVALID_ASSET_FILENAME");
        return name;
    }

    record ImageInfo(String mime, int width, int height) {}

    static ImageInfo image(byte[] bytes) throws Exception {
        String actual =
                bytes.length >= 8
                                && Arrays.equals(
                                        Arrays.copyOf(bytes, 8),
                                        new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10})
                        ? "image/png"
                        : bytes.length >= 3
                                        && (bytes[0] & 255) == 255
                                        && (bytes[1] & 255) == 216
                                        && (bytes[2] & 255) == 255
                                ? "image/jpeg"
                                : bytes.length >= 12
                                                && new String(
                                                                bytes,
                                                                0,
                                                                4,
                                                                StandardCharsets.US_ASCII)
                                                        .equals("RIFF")
                                                && new String(
                                                                bytes,
                                                                8,
                                                                4,
                                                                StandardCharsets.US_ASCII)
                                                        .equals("WEBP")
                                        ? "image/webp"
                                        : null;
        if (actual == null) throw fail(415, "MODEL_IMAGE_FORMAT_NOT_SUPPORTED");
        try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw fail(400, "INVALID_IMAGE_CONTENT");
            var r = readers.next();
            try {
                r.setInput(in, true, true);
                int w = r.getWidth(0), h = r.getHeight(0);
                if (w < 1 || h < 1 || (long) w * h > 20_000_000)
                    throw fail(413, "IMAGE_DIMENSIONS_EXCEEDED");
                if (r.read(0) == null) throw fail(400, "INVALID_IMAGE_CONTENT");
                return new ImageInfo(actual, w, h);
            } finally {
                r.dispose();
            }
        } catch (ConfigurationStore.Failure e) {
            throw e;
        } catch (Exception e) {
            throw fail(400, "INVALID_IMAGE_CONTENT");
        }
    }

    static ImageInfo media(byte[] bytes, String declared) throws Exception {
        String mime =
                Objects.toString(declared, "application/octet-stream")
                        .split(";", 2)[0]
                        .strip()
                        .toLowerCase(Locale.ROOT);
        if (mime.startsWith("audio/")
                || mime.equals("application/octet-stream") && !imageHeader(bytes)) {
            var audio = ModelSpeechProvider.audio(bytes, mime);
            return new ImageInfo(audio.mime(), 0, 0);
        }
        var image = image(bytes);
        if (!mime.equals("application/octet-stream") && !mime.equals(image.mime()))
            throw fail(400, "ASSET_MIME_MISMATCH");
        return image;
    }

    static boolean imageHeader(byte[] bytes) {
        return bytes.length >= 3
                        && ((bytes[0] & 255) == 137 && bytes[1] == 80 && bytes[2] == 78
                                || (bytes[0] & 255) == 255 && (bytes[1] & 255) == 216)
                || bytes.length >= 12
                        && new String(bytes, 8, 4, StandardCharsets.US_ASCII).equals("WEBP");
    }

    JsonNode put(
            Accounts.Actor a,
            String session,
            String retryId,
            String name,
            String mime,
            byte[] bytes)
            throws Exception {
        return put(a, session, retryId, name, mime, bytes, null);
    }

    private JsonNode put(
            Accounts.Actor a,
            String session,
            String retryId,
            String name,
            String mime,
            byte[] bytes,
            String parent)
            throws Exception {
        Path file = ModelMediaFiles.temporary();
        try {
            Files.write(file, bytes);
            return putOwnedFile(a, session, retryId, name, mime, file, parent);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    JsonNode putFile(
            Accounts.Actor a, String session, String retryId, String name, String mime, Path source)
            throws Exception {
        filename(name);
        ModelMediaFiles.size(source, maxBytes);
        Path owned = ModelMediaFiles.temporary();
        try {
            try (var in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                ModelMediaFiles.copy(in, owned, maxBytes);
            }
            return putOwnedFile(a, session, retryId, name, mime, owned, null);
        } finally {
            Files.deleteIfExists(owned);
        }
    }

    private JsonNode putOwnedFile(
            Accounts.Actor a,
            String session,
            String retryId,
            String name,
            String mime,
            Path file,
            String parent)
            throws Exception {
        filename(name);
        long size = ModelMediaFiles.size(file, maxBytes);
        var info = ModelMediaFiles.inspect(file, mime, maxBytes);
        String hash = ModelMediaFiles.digest(file);
        if (blobs == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
        var reserved =
                resources.db.tx(
                        c -> {
                            resources.writeContext(c, a);
                            session(c, a, session);
                            ObjectNode body;
                            String id = null;
                            Long expected = null;
                            if (retryId != null) {
                                var prior = record(c, a, retryId, null, false);
                                if (!prior.path("sessionId").asText().equals(session)
                                        || !prior.path("sha256").asText().equals(hash)
                                        || !prior.path("mime").asText().equals(info.mime())
                                        || !prior.path("name").asText().equals(name))
                                    throw fail(409, "ASSET_RETRY_MISMATCH");
                                if (prior.path("status").asText().equals("ready")) return prior;
                                if (!prior.path("status").asText().equals("upload_failed"))
                                    throw fail(409, "ASSET_UPLOAD_IN_PROGRESS");
                                body = (ObjectNode) prior.deepCopy();
                                Resources.strip(body);
                                id = retryId;
                                expected = prior.path("revision").asLong();
                            } else {
                                if (parent != null) {
                                    var p = record(c, a, parent, null, false);
                                    if (!p.path("sessionId").asText().equals(session))
                                        throw fail(403, "ASSET_PARENT_MISMATCH");
                                }
                                body =
                                        ConfigurationStore.JSON
                                                .createObjectNode()
                                                .put("name", name)
                                                .put("mime", info.mime())
                                                .put("size", size)
                                                .put("sha256", hash)
                                                .put("sessionId", session)
                                                .put(
                                                        "storageDate",
                                                        LocalDate.now(ZoneId.of("Asia/Shanghai"))
                                                                .toString())
                                                .put(
                                                        "category",
                                                        parent != null
                                                                ? "thumbnails"
                                                                : info.mime().startsWith("audio/")
                                                                        ? "audios"
                                                                        : info.mime()
                                                                                        .startsWith(
                                                                                                "video/")
                                                                                ? "videos"
                                                                                : "images")
                                                .putNull("parentAssetId");
                                if (info.width() > 0)
                                    body.put("width", info.width()).put("height", info.height());
                                if (parent != null) body.put("parentAssetId", parent);
                                body.put(
                                        "objectKey",
                                        "model-assets/"
                                                + a.tenantId()
                                                + "/"
                                                + a.spaceId()
                                                + "/"
                                                + a.userId()
                                                + "/"
                                                + session
                                                + "/"
                                                + hash);
                            }
                            long used = 0;
                            for (var row :
                                    rows(
                                            c,
                                            "SELECT r.id,v.body_json FROM studio_res_item_view r JOIN"
                                                + " studio_res_version_view v ON"
                                                + " v.resource_id=r.id AND v.revision=r.revision"
                                                + " WHERE r.kind=? AND r.tenant_id=? AND"
                                                + " r.space_id=? AND r.owner_id=? AND"
                                                + " r.deleted=FALSE",
                                            KIND,
                                            a.tenantId(),
                                            a.spaceId(),
                                            a.userId())) {
                                var b = ConfigurationStore.JSON.readTree(text(row, "body_json"));
                                if (!text(row, "id").equals(retryId)
                                        && Set.of(
                                                        "ready",
                                                        "uploading",
                                                        "deleted",
                                                        "archive_failed",
                                                        "archiving")
                                                .contains(b.path("status").asText()))
                                    used +=
                                            b.has("reservedBytes")
                                                    ? b.path("reservedBytes").asLong()
                                                    : b.path("size").asLong();
                            }
                            if (used + size > quotaBytes) throw fail(413, "ASSET_QUOTA_EXCEEDED");
                            body.put("status", "uploading");
                            return resources.save(c, a, KIND, id, body, expected);
                        });
        if (reserved.path("status").asText().equals("ready")) return publicView(reserved);
        try {
            blobs.putFile(reserved.path("objectKey").asText(), file, info.mime());
            try (var read = readFile(a, reserved)) {
                if (Files.size(read.path()) != size
                        || !ModelMediaFiles.digest(read.path()).equals(hash))
                    throw fail(409, "ASSET_ARCHIVE_MISMATCH");
            }
            return transition(a, reserved, "ready");
        } catch (Exception failure) {
            transition(a, reserved, "upload_failed");
            if (failure instanceof ConfigurationStore.Failure f) throw f;
            throw fail(503, "ASSET_ARCHIVE_UNAVAILABLE");
        }
    }

    private JsonNode transition(Accounts.Actor a, JsonNode expected, String state)
            throws Exception {
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var current = record(c, a, expected.path("id").asText(), null, true);
                    if (current.path("revision").asLong() != expected.path("revision").asLong()
                            || !current.path("status").asText().equals("uploading"))
                        throw fail(409, "ASSET_STATE_CHANGED");
                    var body = (ObjectNode) current.deepCopy();
                    Resources.strip(body);
                    body.put("status", state);
                    return publicView(
                            resources.save(
                                    c,
                                    a,
                                    KIND,
                                    current.path("id").asText(),
                                    body,
                                    current.path("revision").asLong()));
                });
    }

    record OpenedFile(JsonNode metadata, Path path) implements AutoCloseable {
        public void close() throws IOException {
            Files.deleteIfExists(path);
        }
    }

    record OpenedRange(JsonNode metadata, InputStream stream, long length)
            implements AutoCloseable {
        public void close() throws IOException {
            stream.close();
        }
    }

    JsonNode metadata(Accounts.Actor a, String id) throws Exception {
        var r = resources.db.read(c -> record(c, a, id, null, false));
        if (!r.path("status").asText().equals("ready")) throw fail(409, "ASSET_NOT_READY");
        return publicView(r);
    }

    OpenedRange openRange(Accounts.Actor a, String id, long offset, long length) throws Exception {
        var r = resources.db.read(c -> record(c, a, id, null, false));
        if (!r.path("status").asText().equals("ready")) throw fail(409, "ASSET_NOT_READY");
        long size = r.path("size").asLong();
        if (offset < 0 || length < 1 || offset >= size || length > size - offset)
            throw fail(416, "INVALID_ASSET_RANGE");
        if (blobs == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
        String key = r.path("objectKey").asText(),
                expected =
                        "model-assets/"
                                + a.tenantId()
                                + "/"
                                + a.spaceId()
                                + "/"
                                + a.userId()
                                + "/"
                                + r.path("sessionId").asText()
                                + "/"
                                + r.path("sha256").asText();
        if (!key.equals(expected)) throw fail(403, "ASSET_STORAGE_SCOPE_MISMATCH");
        return new OpenedRange(publicView(r), blobs.openRange(key, offset, length, size), length);
    }

    OpenedFile openFile(Accounts.Actor a, String id) throws Exception {
        var r = resources.db.read(c -> record(c, a, id, null, false));
        if (!r.path("status").asText().equals("ready")) throw fail(409, "ASSET_NOT_READY");
        return readFile(a, r);
    }

    OpenedFile openPinFile(Accounts.Actor a, JsonNode pin) throws Exception {
        var r =
                resources.db.read(
                        c ->
                                record(
                                        c,
                                        a,
                                        pin.path("id").asText(),
                                        pin.path("revision").asLong(),
                                        true));
        if (!r.path("versionId").equals(pin.path("versionId"))
                || !r.path("sha256").equals(pin.path("sha256"))
                || !r.path("status").asText().equals("ready"))
            throw fail(409, "ASSET_PIN_MISMATCH");
        return readFile(a, r);
    }

    OpenedFile readFile(Accounts.Actor a, JsonNode r) throws Exception {
        if (blobs == null) throw fail(503, "ASSET_STORE_UNAVAILABLE");
        String prefix =
                "model-assets/"
                        + a.tenantId()
                        + "/"
                        + a.spaceId()
                        + "/"
                        + a.userId()
                        + "/"
                        + r.path("sessionId").asText()
                        + "/";
        String key = r.path("objectKey").asText();
        if (!key.equals(prefix + r.path("sha256").asText()))
            throw fail(403, "ASSET_STORAGE_SCOPE_MISMATCH");
        Path file = ModelMediaFiles.temporary();
        boolean retained = false;
        try {
            blobs.getToFile(key, file, maxBytes);
            if (Files.size(file) > maxBytes
                    || Files.size(file) != r.path("size").asLong()
                    || !ModelMediaFiles.digest(file).equals(r.path("sha256").asText()))
                throw fail(409, "ASSET_HASH_MISMATCH");
            retained = true;
            return new OpenedFile(publicView(r), file);
        } catch (ConfigurationStore.Failure f) {
            throw f;
        } catch (Exception e) {
            throw fail(503, "ASSET_READ_UNAVAILABLE");
        } finally {
            if (!retained) Files.deleteIfExists(file);
        }
    }

    record Opened(JsonNode metadata, byte[] bytes) {}

    Opened open(Accounts.Actor a, String id) throws Exception {
        var record = resources.db.read(c -> record(c, a, id, null, false));
        if (!record.path("status").asText().equals("ready")) throw fail(409, "ASSET_NOT_READY");
        return new Opened(publicView(record), bytes(a, record));
    }

    Opened openPin(Accounts.Actor a, JsonNode pin) throws Exception {
        var fixed =
                resources.db.read(
                        c ->
                                record(
                                        c,
                                        a,
                                        pin.path("id").asText(),
                                        pin.path("revision").asLong(),
                                        true));
        if (!fixed.path("versionId").equals(pin.path("versionId"))
                || !fixed.path("sha256").equals(pin.path("sha256"))
                || !fixed.path("status").asText().equals("ready"))
            throw fail(409, "ASSET_PIN_MISMATCH");
        return new Opened(publicView(fixed), bytes(a, fixed));
    }

    byte[] bytes(Accounts.Actor a, JsonNode r) throws Exception {
        if (r.path("size").asLong() > 32L * 1024 * 1024) throw fail(413, "ASSET_IN_MEMORY_LIMIT");
        try (var file = readFile(a, r)) {
            return Files.readAllBytes(file.path());
        }
    }

    JsonNode delete(Accounts.Actor a, String id) throws Exception {
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var old = record(c, a, id, null, true);
                    if (old.path("status").asText().equals("deleted"))
                        return node(Map.of("id", id, "status", "deleted"));
                    if (Set.of("uploading", "archiving").contains(old.path("status").asText()))
                        throw fail(409, "ASSET_UPLOAD_IN_PROGRESS");
                    var body = (ObjectNode) old.deepCopy();
                    Resources.strip(body);
                    body.put("status", "deleted");
                    resources.save(c, a, KIND, id, body, old.path("revision").asLong());
                    return node(Map.of("id", id, "status", "deleted"));
                });
    }

    JsonNode thumbnail(Accounts.Actor a, String id) throws Exception {
        try (var original = openFile(a, id)) {
            if (!original.metadata().path("mime").asText().startsWith("image/"))
                throw fail(400, "ASSET_THUMBNAIL_NOT_APPLICABLE");
            var image = ImageIO.read(original.path().toFile());
            double scale = Math.min(1, 480.0 / Math.max(image.getWidth(), image.getHeight()));
            var thumb =
                    new BufferedImage(
                            Math.max(1, (int) (image.getWidth() * scale)),
                            Math.max(1, (int) (image.getHeight() * scale)),
                            BufferedImage.TYPE_INT_ARGB);
            var g = thumb.createGraphics();
            g.drawImage(image, 0, 0, thumb.getWidth(), thumb.getHeight(), null);
            g.dispose();
            var output = new ByteArrayOutputStream();
            ImageIO.write(thumb, "png", output);
            return put(
                    a,
                    original.metadata().path("sessionId").asText(),
                    null,
                    "thumbnail.png",
                    "image/png",
                    output.toByteArray(),
                    id);
        }
    }

    JsonNode reconcile(Accounts.Actor a, String id) throws Exception {
        var r = resources.db.read(c -> record(c, a, id, null, false));
        if (r.path("source").asText().equals("generated")) {
            if (generated == null) throw fail(503, "GENERATED_ASSET_STORE_UNAVAILABLE");
            return generated.reconcile(a, id);
        }
        if (r.path("status").asText().equals("ready")) return publicView(r);
        if (r.path("status").asText().equals("uploading")) {
            if (Instant.parse(r.path("updatedAt").asText())
                    .isAfter(Instant.now().minusSeconds(600)))
                throw fail(409, "ASSET_UPLOAD_IN_PROGRESS");
        } else if (!r.path("status").asText().equals("upload_failed"))
            throw fail(409, "ASSET_RECONCILE_NOT_APPLICABLE");
        try (var verified = readFile(a, r)) {}
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var current = record(c, a, id, null, false);
                    if (!current.path("revision").equals(r.path("revision")))
                        throw fail(409, "ASSET_STATE_CHANGED");
                    var body = (ObjectNode) current.deepCopy();
                    Resources.strip(body);
                    body.put("status", "ready");
                    return publicView(
                            resources.save(
                                    c, a, KIND, id, body, current.path("revision").asLong()));
                });
    }

    ArrayNode pin(Connection c, Accounts.Actor a, JsonNode attachments, String requestedSession)
            throws Exception {
        var pins = ConfigurationStore.JSON.createArrayNode();
        if (attachments.isMissingNode()) return pins;
        if (!attachments.isArray() || attachments.size() > 8)
            throw fail(400, "INVALID_ATTACHMENTS");
        var seen = new HashSet<String>();
        String session = requestedSession;
        long total = 0;
        for (var id : attachments) {
            if (!id.isTextual() || !seen.add(id.asText())) throw fail(400, "INVALID_ATTACHMENTS");
            var r = record(c, a, id.asText(), null, false);
            if (!r.path("status").asText().equals("ready")) throw fail(409, "ASSET_NOT_READY");
            if (session == null) session = r.path("sessionId").asText();
            if (!session.equals(r.path("sessionId").asText()))
                throw fail(400, "ATTACHMENT_SESSION_MISMATCH");
            total += r.path("size").asLong();
            if (total > 32 * 1024 * 1024) throw fail(413, "MODEL_INPUT_ASSET_LIMIT");
            pins.add(publicView(r));
        }
        return pins;
    }

    JsonNode hydrate(Accounts.Actor a, JsonNode snapshot) throws Exception {
        var out = (ObjectNode) snapshot.deepCopy();
        String adapter = out.at("/endpoint/adapter").asText();
        var loaded = new HashMap<String, Opened>();
        long total = 0;
        for (var m : out.path("messages")) {
            var pins = m.path("assetPins");
            if (pins.isEmpty()) continue;
            if (!out.path("capabilities").path("vision").asBoolean())
                throw fail(400, "MODEL_VISION_UNSUPPORTED");
            var content = ConfigurationStore.JSON.createArrayNode();
            content.addObject()
                    .put("type", adapter.equals("openai-responses") ? "input_text" : "text")
                    .put("text", m.path("content").asText());
            for (var pin : pins) {
                String key = pin.path("id").asText() + ":" + pin.path("revision").asLong();
                var image = loaded.get(key);
                if (image == null) {
                    var fixed =
                            resources.db.read(
                                    c ->
                                            record(
                                                    c,
                                                    a,
                                                    pin.path("id").asText(),
                                                    pin.path("revision").asLong(),
                                                    true));
                    if (!fixed.path("versionId").equals(pin.path("versionId"))
                            || !fixed.path("sha256").equals(pin.path("sha256"))
                            || !fixed.path("status").asText().equals("ready"))
                        throw fail(409, "ASSET_PIN_MISMATCH");
                    image = new Opened(publicView(fixed), bytes(a, fixed));
                    loaded.put(key, image);
                    total += image.bytes().length;
                    if (total > 32 * 1024 * 1024) throw fail(413, "MODEL_INPUT_ASSET_LIMIT");
                }
                String mime = image.metadata().path("mime").asText();
                if (!mime.startsWith("image/")) throw fail(400, "MODEL_CHAT_IMAGE_REQUIRED");
                String encoded = Base64.getEncoder().encodeToString(image.bytes());
                var block = content.addObject();
                if (adapter.equals("anthropic")) {
                    block.put("type", "image")
                            .putObject("source")
                            .put("type", "base64")
                            .put("media_type", mime)
                            .put("data", encoded);
                } else if (adapter.equals("openai-responses"))
                    block.put("type", "input_image")
                            .put("image_url", "data:" + mime + ";base64," + encoded);
                else
                    block.put("type", "image_url")
                            .putObject("image_url")
                            .put("url", "data:" + mime + ";base64," + encoded);
            }
            ((ObjectNode) m).set("content", content);
            ((ObjectNode) m).remove("assetPins");
        }
        for (var m : out.path("messages")) ((ObjectNode) m).remove("assetPins");
        return out;
    }

    static JsonNode evidence(JsonNode request) {
        var copy = request.deepCopy();
        redact(copy);
        return copy;
    }

    private static void redact(JsonNode value) {
        if (value.isObject()) {
            var object = (ObjectNode) value;
            var keys = new ArrayList<String>();
            value.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) {
                var child = value.get(key);
                if (child.isTextual()
                        && (child.asText().startsWith("data:image/")
                                || key.equals("data")
                                        && value.path("type").asText().equals("base64"))) {
                    object.put(key, "[image bytes omitted from request evidence]");
                } else redact(child);
            }
        } else if (value.isArray()) value.forEach(ModelAssets::redact);
    }
}
