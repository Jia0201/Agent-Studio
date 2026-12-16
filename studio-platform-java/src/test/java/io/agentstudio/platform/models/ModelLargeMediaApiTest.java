package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.net.*;
import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Run this test alone with -Xmx128m. Actual large file HTTP + H2 + file-backed object storage; no
 * vendor/remote DB.
 */
class ModelLargeMediaApiTest {
    static final String ORIGIN = "http://127.0.0.1:5180",
            BOUNDARY = "studio-controlled-boundary-20261102";
    static final long MIB = 1024L * 1024;
    @TempDir Path directory;
    Jdbc db;
    Accounts accounts;
    Accounts.Actor actor;
    Resources resources;
    ModelAssets assets;
    WorkbenchFixture api;
    PlatformServer server;
    String base, session;
    HttpClient client;
    HttpServer parser;
    ExecutorService parserThreads;
    final Map<String, Path> objects = new ConcurrentHashMap<>();
    final AtomicInteger writes = new AtomicInteger(),
            reads = new AtomicInteger(),
            byteCalls = new AtomicInteger();
    final AtomicLong rangeBytes = new AtomicLong();
    final AtomicInteger rangeClosed = new AtomicInteger();
    final List<Path> downloadedCopies = new CopyOnWriteArrayList<>();
    volatile boolean failAfterPut;
    final ModelAssets.Blobs blobs =
            new ModelAssets.Blobs() {
                public void put(String key, byte[] bytes, String mime) {
                    byteCalls.incrementAndGet();
                    throw new AssertionError(
                            "Byte-array blob upload must not be used by large HTTP files");
                }

                public byte[] get(String key) {
                    byteCalls.incrementAndGet();
                    throw new AssertionError(
                            "Byte-array blob download must not be used by large HTTP files");
                }

                public void putFile(String key, Path file, String mime) throws Exception {
                    writes.incrementAndGet();
                    Path target = directory.resolve("blob-" + Passwords.digest(key));
                    Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                    objects.put(key, target);
                    if (failAfterPut)
                        throw new IOException(
                                "Controlled storage acknowledgement lost after full write");
                }

                public InputStream openRange(
                        String key, long offset, long length, long expectedSize) throws Exception {
                    reads.incrementAndGet();
                    Path source = objects.get(key);
                    if (source == null || Files.size(source) != expectedSize)
                        throw fail(409, "ASSET_HASH_MISMATCH");
                    var channel = Files.newByteChannel(source, StandardOpenOption.READ);
                    channel.position(offset);
                    var stream = java.nio.channels.Channels.newInputStream(channel);
                    return new InputStream() {
                        long remaining = length;
                        boolean closed;

                        public int read() throws IOException {
                            byte[] one = new byte[1];
                            return read(one, 0, 1) == -1 ? -1 : one[0] & 255;
                        }

                        public int read(byte[] b, int off, int len) throws IOException {
                            if (remaining == 0) return -1;
                            int n = stream.read(b, off, (int) Math.min(len, remaining));
                            if (n > 0) {
                                remaining -= n;
                                rangeBytes.addAndGet(n);
                            }
                            return n;
                        }

                        public void close() throws IOException {
                            if (!closed) {
                                closed = true;
                                rangeClosed.incrementAndGet();
                                stream.close();
                            }
                        }
                    };
                }

                public void getToFile(String key, Path target, long max) throws Exception {
                    reads.incrementAndGet();
                    downloadedCopies.add(target);
                    Path source = objects.get(key);
                    if (source == null)
                        throw new FileNotFoundException("Controlled missing object");
                    try (var in = Files.newInputStream(source);
                            var out = Files.newOutputStream(target)) {
                        byte[] buffer = new byte[8192];
                        long length = 0;
                        for (int n; (n = in.read(buffer)) >= 0; ) {
                            length += n;
                            if (length > max) throw fail(413, "ASSET_TOO_LARGE");
                            out.write(buffer, 0, n);
                        }
                    } catch (Exception failure) {
                        System.out.println(
                                "CONTROLLED_BLOB_READ_FAILURE class="
                                        + failure.getClass().getSimpleName()
                                        + " message="
                                        + failure.getMessage()
                                        + " usableBytes="
                                        + Files.getFileStore(directory).getUsableSpace());
                        throw failure;
                    }
                }
            };

    @BeforeEach
    void setup() throws Exception {
        db = ModelDatabaseFixture.install();
        accounts = new Accounts(db, true);
        var ids =
                accounts.bootstrap(
                        "19900000888", "Controlled-large-media-password", "Large media fixture");
        actor =
                db.read(
                        c ->
                                Accounts.actor(
                                        one(c, Accounts.CONTEXT + " AND u.id=?", ids.get("userId")),
                                        "controlled"));
        resources = new Resources(db, new byte[32], Set.of());
        session = id();
        db.tx(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_model_asset_session_view"
                                + " (id,tenant_id,space_id,user_id,kind,created_at) VALUES"
                                + " (?,?,?,?,?,?)",
                            session,
                            actor.tenantId(),
                            actor.spaceId(),
                            actor.userId(),
                            "experiment",
                            System.currentTimeMillis());
                    return null;
                });
        api = new WorkbenchFixture(accounts, resources, Set.of(ORIGIN), false);
        install(128 * 1024 * 1024, 256 * MIB);
        server =
                new PlatformServer(
                        0,
                        new ConfigurationStore(db.source, db.schema),
                        Map.of(),
                        null,
                        api.build());
        server.start();
        base = "http://127.0.0.1:" + server.port();
        client =
                HttpClient.newBuilder()
                        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                        .build();
        var challenge =
                jsonResponse(
                        200,
                        client.send(
                                request("/api/auth/captcha").GET().build(),
                                HttpResponse.BodyHandlers.ofString()));
        jsonResponse(
                200,
                client.send(
                        request("/api/auth/login/password")
                                .header("Origin", ORIGIN)
                                .header("X-Studio-Request", "1")
                                .header("Content-Type", "application/json")
                                .POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                json(
                                                        Map.of(
                                                                "phone",
                                                                "19900000888",
                                                                "password",
                                                                "Controlled-large-media-password",
                                                                "challengeId",
                                                                challenge
                                                                        .path("challengeId")
                                                                        .asText(),
                                                                "captcha",
                                                                "T3ST"))))
                                .build(),
                        HttpResponse.BodyHandlers.ofString()));
    }

    @AfterEach
    void close() throws Exception {
        if (server != null) server.close();
        if (parser != null) parser.stop(0);
        if (parserThreads != null) {
            parserThreads.shutdownNow();
            assertTrue(parserThreads.awaitTermination(5, TimeUnit.SECONDS));
        }
        if (db != null)
            db.read(
                    c -> {
                        c.createStatement().execute("SHUTDOWN");
                        return null;
                    });
    }

    void install(int max, long quota) {
        assets = new ModelAssets(resources, blobs, max, quota);
        api.artifacts = new ArtifactApi(assets);
    }

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(90));
    }

    JsonNode jsonResponse(int code, HttpResponse<String> response) throws Exception {
        assertEquals(code, response.statusCode(), response.body());
        return ConfigurationStore.JSON.readTree(response.body());
    }

    static byte[] header(String boundary) {
        return ("--"
                        + boundary
                        + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\";"
                        + " filename=\"controlled.wav\"\r\n"
                        + "Content-Type: audio/wav\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] tail(String boundary) {
        return ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    HttpRequest.BodyPublisher multipart(Path file) throws Exception {
        return HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofByteArray(header(BOUNDARY)),
                HttpRequest.BodyPublishers.ofFile(file),
                HttpRequest.BodyPublishers.ofByteArray(tail(BOUNDARY)));
    }

    HttpResponse<String> upload(Path file, String query) throws Exception {
        return client.send(
                request("/api/artifacts?sessionId=" + session + query)
                        .header("Origin", ORIGIN)
                        .header("X-Studio-Request", "1")
                        .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                        .POST(multipart(file))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static Path wav(Path file, long total) throws Exception {
        if (total < 46 || (total & 1) != 0) throw new IllegalArgumentException();
        var header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII))
                .putInt((int) (total - 8))
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII))
                .putInt(16)
                .putShort((short) 1)
                .putShort((short) 1)
                .putInt(8000)
                .putInt(16000)
                .putShort((short) 2)
                .putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII))
                .putInt((int) (total - 44));
        byte[] block = new byte[8192];
        for (int i = 0; i < block.length; i++) block[i] = (byte) (i % 251);
        try (var out = Files.newOutputStream(file)) {
            out.write(header.array());
            for (long remaining = total - 44; remaining > 0; ) {
                int n = (int) Math.min(remaining, block.length);
                out.write(block, 0, n);
                remaining -= n;
            }
        }
        return file;
    }

    static String digest(Path file) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) >= 0; ) if (n > 0) hash.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    @Test
    void actual96MiBUploadDownloadAndRangeWorkWithoutByteArrayBlobApi() throws Exception {
        long usable = Files.getFileStore(directory).getUsableSpace(), required = 768 * MIB;
        System.out.println(
                "LARGE_MEDIA_DISK_PREFLIGHT usableBytes="
                        + usable
                        + " expectedPeakBytes="
                        + (480 * MIB)
                        + " requiredWithMargin="
                        + required);
        assertTrue(
                usable >= required,
                "96 MiB fixture requires 768 MiB free temporary disk including margin");
        Path original = wav(directory.resolve("large.wav"), 96 * MIB);
        String hash = digest(original);
        var peak = new AtomicLong();
        var monitor = Executors.newSingleThreadScheduledExecutor();
        monitor.scheduleAtFixedRate(
                () ->
                        peak.accumulateAndGet(
                                ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(),
                                Math::max),
                0,
                5,
                TimeUnit.MILLISECONDS);
        try {
            var saved = jsonResponse(201, upload(original, ""));
            assertEquals(96 * MIB, saved.path("size").asLong());
            assertEquals(hash, saved.path("sha256").asText());
            assertEquals("audio/wav", saved.path("mime").asText());
            String id = saved.path("id").asText();
            Path output = directory.resolve("download.wav");
            var full =
                    client.send(
                            request("/api/artifacts/" + id).GET().build(),
                            HttpResponse.BodyHandlers.ofFile(output));
            assertEquals(200, full.statusCode());
            assertEquals(96 * MIB, Files.size(output));
            assertEquals(hash, digest(output));
            assertEquals("bytes", full.headers().firstValue("Accept-Ranges").orElseThrow());
            assertEquals(96 * MIB, rangeBytes.get());
            long beforeRange = rangeBytes.get();
            var first =
                    client.send(
                            request("/api/artifacts/" + id)
                                    .header("Range", "bytes=0-43")
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, first.statusCode());
            assertEquals(44, first.body().length);
            assertEquals(
                    44, rangeBytes.get() - beforeRange, "range must not read the whole object");
            assertEquals(
                    "bytes 0-43/" + (96 * MIB),
                    first.headers().firstValue("Content-Range").orElseThrow());
            assertEquals("RIFF", new String(first.body(), 0, 4, StandardCharsets.US_ASCII));
            beforeRange = rangeBytes.get();
            var suffix =
                    client.send(
                            request("/api/artifacts/" + id)
                                    .header("Range", "bytes=-31")
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, suffix.statusCode());
            assertEquals(31, suffix.body().length);
            assertEquals(31, rangeBytes.get() - beforeRange);
            try (var source = new RandomAccessFile(original.toFile(), "r")) {
                source.seek(96 * MIB - 31);
                byte[] expected = new byte[31];
                source.readFully(expected);
                assertArrayEquals(expected, suffix.body());
            }
            var invalid =
                    client.send(
                            request("/api/artifacts/" + id)
                                    .header("Range", "bytes=" + (96 * MIB) + "-")
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(416, invalid.statusCode());
            assertEquals(
                    "bytes */" + (96 * MIB),
                    invalid.headers().firstValue("Content-Range").orElseThrow());
            assertEquals(0, byteCalls.get());
            assertEquals(1, writes.get());
            assertEquals(3, rangeClosed.get());
            for (Path temporary : downloadedCopies)
                assertFalse(Files.exists(temporary), "HTTP/private verification copies must close");
        } finally {
            monitor.shutdownNow();
            assertTrue(monitor.awaitTermination(5, TimeUnit.SECONDS));
            System.out.println(
                    "LARGE_MEDIA_EVIDENCE bytes="
                            + Files.size(original)
                            + " maxHeap="
                            + Runtime.getRuntime().maxMemory()
                            + " sampledPeakHeap="
                            + peak.get()
                            + " byteArrayBlobCalls="
                            + byteCalls.get()
                            + " hash="
                            + hash);
        }
    }

    @Test
    void committedObjectAfterLostStorageAckReconcilesWithoutUploadingAgain() throws Exception {
        Path file = wav(directory.resolve("reconcile.wav"), 33 * MIB);
        failAfterPut = true;
        jsonResponse(503, upload(file, ""));
        var failed = assets.list(actor, session, null).get(0);
        assertEquals("upload_failed", failed.path("status").asText());
        assertEquals(1, writes.get());
        failAfterPut = false;
        var repaired =
                jsonResponse(
                        200,
                        client.send(
                                request(
                                                "/api/artifacts/"
                                                        + failed.path("id").asText()
                                                        + "/reconcile")
                                        .header("Origin", ORIGIN)
                                        .header("X-Studio-Request", "1")
                                        .header("Content-Type", "application/json")
                                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString()));
        assertEquals("ready", repaired.path("status").asText());
        assertEquals(1, writes.get());
        assertEquals(digest(file), repaired.path("sha256").asText());
        assertEquals(0, byteCalls.get());
        jsonResponse(201, upload(file, "&retryId=" + failed.path("id").asText()));
        assertEquals(1, writes.get(), "ready receipt reupload does not write storage again");
        try (var changed = new RandomAccessFile(file.toFile(), "rw")) {
            changed.seek(Files.size(file) - 1);
            changed.write(99);
        }
        jsonResponse(409, upload(file, "&retryId=" + failed.path("id").asText()));
        assertEquals(1, writes.get());
    }

    @Test
    void overLimitAndQuotaFailuresDoNotWriteObjects() throws Exception {
        Path file = wav(directory.resolve("too-large.wav"), 33 * MIB);
        install(32 * 1024 * 1024, 64 * MIB);
        var rejected = upload(file, "");
        assertEquals("ASSET_TOO_LARGE", jsonResponse(413, rejected).path("code").asText());
        assertEquals("close", rejected.headers().firstValue("Connection").orElse(""));
        assertEquals(0, writes.get());
        assertTrue(assets.list(actor, session, null).isEmpty());
        install(64 * 1024 * 1024, 32 * MIB);
        assertEquals(
                "ASSET_QUOTA_EXCEEDED", jsonResponse(413, upload(file, "")).path("code").asText());
        assertEquals(0, writes.get());
        assertTrue(assets.list(actor, session, null).isEmpty());
    }

    @Test
    void privateRangeAndUploadRequireTheActualAccountAndWorkspace() throws Exception {
        Path file = wav(directory.resolve("private.wav"), 46);
        var saved = jsonResponse(201, upload(file, ""));
        String id = saved.path("id").asText();
        int before = reads.get();
        var anonymous = HttpClient.newHttpClient();
        assertEquals(
                401,
                anonymous
                        .send(
                                request("/api/artifacts/" + id)
                                        .header("Range", "bytes=0-3")
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString())
                        .statusCode());
        String another = id();
        db.tx(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_org_space_view"
                                + " (id,tenant_id,name,is_default,enabled,created_at) VALUES"
                                + " (?,?,?,FALSE,TRUE,?)",
                            another,
                            actor.tenantId(),
                            "Other space",
                            System.currentTimeMillis());
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view"
                                    + " (space_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                            another,
                            actor.userId());
                    return null;
                });
        jsonResponse(
                200,
                client.send(
                        request("/api/me/context")
                                .header("Origin", ORIGIN)
                                .header("X-Studio-Request", "1")
                                .header("Content-Type", "application/json")
                                .POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                json(Map.of("workspaceId", another))))
                                .build(),
                        HttpResponse.BodyHandlers.ofString()));
        assertEquals(
                404,
                client.send(
                                request("/api/artifacts/" + id).GET().build(),
                                HttpResponse.BodyHandlers.ofString())
                        .statusCode());
        assertEquals(404, upload(file, "").statusCode());
        assertEquals(before, reads.get());
        assertEquals(1, writes.get());
    }

    void parser() throws Exception {
        parser = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        parserThreads = Executors.newCachedThreadPool();
        parser.setExecutor(parserThreads);
        parser.createContext(
                "/parse",
                exchange -> {
                    Path temporary = null, folder = null;
                    int status = 200;
                    String body;
                    try (var parsed = ModelMultipartUpload.read(exchange, 128 * MIB)) {
                        temporary = parsed.path;
                        folder = parsed.directory;
                        body =
                                json(
                                        Map.of(
                                                "size",
                                                Files.size(parsed.path),
                                                "sha256",
                                                digest(parsed.path)));
                    } catch (Exception e) {
                        status = e instanceof ConfigurationStore.Failure f ? f.status : 500;
                        body =
                                "{\"error\":\""
                                        + (e instanceof ConfigurationStore.Failure
                                                ? e.getMessage()
                                                : "CONTROLLED_ERROR")
                                        + "\"}";
                    }
                    if (temporary != null && (Files.exists(temporary) || Files.exists(folder))) {
                        status = 500;
                        body = "{\"error\":\"TEMPORARY_LEAK\"}";
                    }
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
        parser.start();
    }

    HttpResponse<String> parse(byte[] body, String boundary) throws Exception {
        return client.send(
                HttpRequest.newBuilder(
                                URI.create(
                                        "http://127.0.0.1:"
                                                + parser.getAddress().getPort()
                                                + "/parse"))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    static byte[] join(byte[]... parts) throws IOException {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part);
        return out.toByteArray();
    }

    @Test
    void parserRejectsTruncatedMultiPartAndTrailingJunk() throws Exception {
        parser();
        byte[] payload = new byte[] {1, 2, 3, 4};
        jsonResponse(400, parse(join(header(BOUNDARY), payload), BOUNDARY));
        jsonResponse(
                400,
                parse(
                        join(
                                header(BOUNDARY),
                                payload,
                                ("\r\n--"
                                                + BOUNDARY
                                                + "\r\n"
                                                + "Content-Disposition: form-data;"
                                                + " name=\"extra\"\r\n\r\n"
                                                + "x")
                                        .getBytes(StandardCharsets.US_ASCII),
                                tail(BOUNDARY)),
                        BOUNDARY));
        jsonResponse(
                400,
                parse(join(header(BOUNDARY), payload, tail(BOUNDARY), new byte[] {'x'}), BOUNDARY));
    }

    @Test
    void parserPreservesNearBoundaryBytesAcrossItsReadBuffer() throws Exception {
        parser();
        byte[] payload = new byte[131100];
        Arrays.fill(payload, (byte) 42);
        byte[] prefix =
                ("\r\n--" + BOUNDARY + "X-not-a-delimiter").getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(prefix, 0, payload, 65535 - header(BOUNDARY).length, prefix.length);
        byte[] almostEnd = ("\r\n--" + BOUNDARY + "--XYZ").getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(almostEnd, 0, payload, 100000, almostEnd.length);
        payload[payload.length - 1] = '\r';
        var parsed =
                jsonResponse(200, parse(join(header(BOUNDARY), payload, tail(BOUNDARY)), BOUNDARY));
        assertEquals(payload.length, parsed.path("size").asLong());
        assertEquals(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload)),
                parsed.path("sha256").asText());
    }

    @Test
    void byteRangesUseLongOffsetsWithoutIntegerOverflow() {
        assertArrayEquals(
                new long[] {3_000_000_000L, 3_000_000_099L},
                ArtifactApi.range("bytes=3000000000-3000000099", 4_000_000_000L));
        assertEquals(
                416,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> ArtifactApi.range("bytes=0-1,3-4", 100))
                        .status);
    }
}
