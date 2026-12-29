package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.minio.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

public final class AccountAssets {
    public interface Blobs {
        void put(String key, byte[] value) throws Exception;

        byte[] get(String key) throws Exception;
    }

    public static Blobs minio(String endpoint, String user, String password, String bucket) {
        var client =
                MinioClient.builder()
                        .endpoint(endpoint)
                        .credentials(user, password)
                        .region("us-east-1")
                        .httpClient(
                                new okhttp3.OkHttpClient.Builder()
                                        .proxy(java.net.Proxy.NO_PROXY)
                                        .connectTimeout(5, TimeUnit.SECONDS)
                                        .callTimeout(15, TimeUnit.SECONDS)
                                        .retryOnConnectionFailure(false)
                                        .build())
                        .build();
        return new Blobs() {
            public void put(String key, byte[] value) throws Exception {
                client.putObject(
                        PutObjectArgs.builder().bucket(bucket).object(key).stream(
                                        new ByteArrayInputStream(value), value.length, -1)
                                .contentType("image/png")
                                .build());
            }

            public byte[] get(String key) throws Exception {
                try (var in =
                        client.getObject(
                                GetObjectArgs.builder().bucket(bucket).object(key).build())) {
                    return in.readNBytes(1024 * 1024);
                }
            }
        };
    }

    final Accounts accounts;
    public final Blobs blobs;

    public AccountAssets(Accounts accounts, Blobs blobs) {
        this.accounts = accounts;
        this.blobs = blobs;
    }

    public static byte[] image(byte[] bytes) throws Exception {
        if (bytes.length > 5 * 1024 * 1024) throw fail(413, "AVATAR_TOO_LARGE");
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw fail(400, "INVALID_AVATAR");
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if (!Set.of("png", "jpeg", "jpg", "webp")
                        .contains(reader.getFormatName().toLowerCase(Locale.ROOT)))
                    throw fail(400, "INVALID_AVATAR");
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 1 || h < 1 || (long) w * h > 20_000_000)
                    throw fail(400, "AVATAR_DIMENSIONS");
                var original = reader.read(0);
                var resized = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
                var g = resized.createGraphics();
                g.setRenderingHint(
                        java.awt.RenderingHints.KEY_INTERPOLATION,
                        java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                int side = Math.min(w, h);
                g.drawImage(
                        original,
                        0,
                        0,
                        256,
                        256,
                        (w - side) / 2,
                        (h - side) / 2,
                        (w + side) / 2,
                        (h + side) / 2,
                        null);
                g.dispose();
                var out = new ByteArrayOutputStream();
                ImageIO.write(resized, "png", out);
                return out.toByteArray();
            } finally {
                reader.dispose();
            }
        }
    }

    public static byte[] multipart(HttpExchange x) throws Exception {
        String type = Objects.toString(x.getRequestHeaders().getFirst("Content-Type"), "");
        var match =
                java.util.regex.Pattern.compile(
                                "^multipart/form-data;\\s*boundary=(?:\"([^\"]+)\"|([^;\\s]+))$")
                        .matcher(type);
        if (!match.matches()) throw fail(400, "INVALID_MULTIPART");
        String boundary = match.group(1) != null ? match.group(1) : match.group(2);
        if (boundary.length() > 100) throw fail(400, "INVALID_MULTIPART");
        byte[] bytes = x.getRequestBody().readNBytes(5 * 1024 * 1024 + 8193);
        if (bytes.length > 5 * 1024 * 1024 + 8192) throw fail(413, "AVATAR_TOO_LARGE");
        String raw = new String(bytes, StandardCharsets.ISO_8859_1),
                prefix = "--" + boundary + "\r\n",
                end = "\r\n--" + boundary + "--";
        int header = raw.indexOf("\r\n\r\n"), last = raw.indexOf(end);
        if (!raw.startsWith(prefix)
                || header < 0
                || header > 4096
                || last < header
                || !raw.substring(last + end.length()).isBlank())
            throw fail(400, "INVALID_MULTIPART");
        String headers = raw.substring(prefix.length(), header);
        if (!headers.matches("(?s).*Content-Disposition: form-data;[^\r\n]*name=\"file\"[^\r\n]*.*")
                || raw.substring(header + 4, last).contains("\r\n--" + boundary))
            throw fail(400, "SINGLE_FILE_REQUIRED");
        return Arrays.copyOfRange(bytes, header + 4, last);
    }

    Object upload(Accounts.Actor a, byte[] source) throws Exception {
        accounts.rate("avatar:" + a.userId(), 10);
        byte[] clean = image(source);
        String id = id(), key = "accounts/" + a.userId() + "/avatars/" + id + ".png";
        blobs.put(key, clean);
        accounts.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_iam_user_view SET avatar_json=? WHERE id=?",
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(Map.of("id", id, "key", key))),
                            a.userId());
                    audit(c, a, "avatar.updated", id);
                    return null;
                });
        return accounts.profile(a);
    }

    // Only immutable PNG bytes are reused. Every GET still verifies the current session and avatar
    // pointer.
    final Map<String, byte[]> images = new LinkedHashMap<>(16, .75f, true);

    HttpApi.Result read(HttpExchange exchange, Map<String, Object> profile) throws Exception {
        String value = text(profile, "avatar_json");
        if (value.isEmpty()) throw fail(404, "AVATAR_NOT_FOUND");
        var stored = ConfigurationStore.JSON.readTree(value);
        String key = stored.path("key").asText(), id = stored.path("id").asText();
        if (id.isBlank()
                || !key.equals("accounts/" + text(profile, "user_id") + "/avatars/" + id + ".png"))
            throw fail(403, "AVATAR_FORBIDDEN");
        String etag = "\"" + id + "\"";
        var headers = exchange.getResponseHeaders();
        headers.set("ETag", etag);
        headers.set("Cache-Control", "private, no-cache");
        headers.set("Vary", "Cookie");
        String conditional = exchange.getRequestHeaders().getFirst("If-None-Match");
        if (conditional != null)
            for (String tag : conditional.split(",")) {
                String candidate = tag.trim();
                if (candidate.equals(etag)
                        || candidate.equals("W/" + etag)
                        || candidate.equals("*")) return new HttpApi.Result(304, null);
            }
        byte[] bytes;
        synchronized (images) {
            bytes = images.get(key);
        }
        if (bytes == null) {
            bytes = blobs.get(key);
            synchronized (images) {
                if (images.size() >= 16) images.remove(images.keySet().iterator().next());
                images.put(key, bytes);
            }
        }
        return HttpApi.ok(new HttpApi.Binary(bytes, "image/png"));
    }

    Object delete(Accounts.Actor a) throws Exception {
        accounts.db.tx(
                c -> {
                    update(c, "UPDATE studio_iam_user_view SET avatar_json=NULL WHERE id=?", a.userId());
                    audit(c, a, "avatar.removed", a.userId());
                    return null;
                });
        return accounts.profile(a);
    }
}
