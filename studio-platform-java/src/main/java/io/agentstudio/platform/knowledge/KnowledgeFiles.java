package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import static io.agentstudio.contracts.KnowledgeProtocol.MAX_CHUNK_CHARS;
import static io.agentstudio.contracts.KnowledgeProtocol.MAX_EXTRACTED_CHARS;

import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillPackagesApi;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Encrypted immutable parts, each small enough to reuse the bounded platform blob transport. */
final class KnowledgeFiles {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(KnowledgeFiles.class);
    private static final int READ_ATTEMPTS = 3;

    record Chunk(int index, int page, int startLine, int endLine, String heading, String text,
            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean table) {
        public Chunk(int index, int page, int startLine, int endLine, String heading, String text) {
            this(index, page, startLine, endLine, heading, text, false);
        }

        Chunk {
            if (index < 0 || page < 0 || startLine < 1 || endLine < startLine || heading == null
                    || heading.length() > 200 || text == null || text.isBlank() || text.length() > (table ? MAX_EXTRACTED_CHARS : MAX_CHUNK_CHARS))
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        }
        @Override public String toString() { return "Chunk[redacted]"; }
    }

    record Entry(String documentId, String filename, Chunk chunk) {
        @Override public String toString() { return "Entry[redacted]"; }
    }

    private static final int PART = 1_500_000, LIMIT = 64 * 1024 * 1024;
    private final Resources resources;
    private final SkillPackagesApi.Blobs blobs;

    KnowledgeFiles(Resources resources, SkillPackagesApi.Blobs blobs) {
        this.resources = resources;
        this.blobs = blobs;
    }

    void available() {
        if (blobs == null) throw fail(503, "KNOWLEDGE_STORAGE_UNAVAILABLE");
    }

    private String key(JsonNode data, String part, int i) {
        return "knowledge/"
                + data.path("baseId").asText()
                + "/"
                + (part.equals("index") ? data.path("indexObjectId").asText(data.path("objectId").asText())
                        : data.path("objectId").asText())
                + "/"
                + part
                + "-"
                + i
                + ".bin";
    }

    private record ReadFailure(String reason, boolean retryable) {}

    // Log only a bounded category or HTTP status, never the object key or MinIO response.
    private static ReadFailure classify(Exception error) {
        int status = 0;
        if (error instanceof io.minio.errors.ServerException server) status = server.statusCode();
        if (error instanceof io.minio.errors.ErrorResponseException response && response.response() != null)
            status = response.response().code();
        if (status > 0)
            return new ReadFailure("HTTP_" + status, switch (status) {
                case 408, 429, 500, 502, 503, 504 -> true;
                default -> false;
            });
        if (error instanceof java.net.SocketTimeoutException) return new ReadFailure("TIMEOUT", true);
        if (error instanceof java.net.SocketException || error instanceof EOFException
                || error.getCause() instanceof EOFException || error instanceof io.minio.errors.InsufficientDataException)
            return new ReadFailure("CONNECTION", true);
        return new ReadFailure("UNAVAILABLE", false);
    }

    // Encrypted parts are immutable. Recover a dropped GET on an idle connection but never
    // replay the upload, a model call or a build. A slow request consumes the retry window.
    private byte[] readPart(String key, String kind) {
        long start = System.nanoTime();
        for (int attempt = 1; attempt <= READ_ATTEMPTS; attempt++) {
            try {
                byte[] content = blobs.get(key);
                if (content != null) return content;
                LOG.warn("Knowledge storage read part={} reason=MISSING", kind);
                break;
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                var cause = classify(failure);
                if (!cause.retryable() || attempt == READ_ATTEMPTS || Thread.currentThread().isInterrupted()
                        || System.nanoTime() - start >= java.util.concurrent.TimeUnit.SECONDS.toNanos(2)) {
                    LOG.warn("Knowledge storage read part={} reason={} attempts={}", kind, cause.reason(), attempt);
                    break;
                }
                try {
                    Thread.sleep(100L << (attempt - 1));
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw fail(503, "KNOWLEDGE_STORAGE_UNAVAILABLE");
    }

    void write(JsonNode data, String kind, byte[] bytes) throws Exception {
        available();
        if (bytes.length > LIMIT) throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
        for (int offset = 0; offset < bytes.length; offset += PART) {
            String key = key(data, kind, offset / PART);
            var slice = Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + PART));
            var cipher =
                    resources
                            .encrypt(Base64.getEncoder().encodeToString(slice), key)
                            .getBytes(StandardCharsets.US_ASCII);
            try {
                blobs.put(key, cipher);
            } catch (Exception unavailable) {
                if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                throw fail(503, "KNOWLEDGE_STORAGE_UNAVAILABLE");
            }
            if (!Arrays.equals(cipher, readPart(key, kind))) throw fail(503, "KNOWLEDGE_STORAGE_UNAVAILABLE");
        }
    }

    byte[] read(JsonNode data, String kind, int bytes) throws Exception {
        available();
        if (bytes < 1 || bytes > LIMIT) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        byte[] result = new byte[bytes];
        for (int offset = 0; offset < bytes; offset += PART) {
            String key = key(data, kind, offset / PART);
            byte[] content = readPart(key, kind);
            try {
                var encrypted = new String(content, StandardCharsets.US_ASCII);
                byte[] part = Base64.getDecoder().decode(resources.decrypt(encrypted, key));
                if (part.length != Math.min(bytes - offset, PART))
                    throw fail(409, "KNOWLEDGE_INDEX_INVALID");
                System.arraycopy(part, 0, result, offset, part.length);
            } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            }
        }
        return result;
    }

    byte[] original(KnowledgeStore.Doc doc) throws Exception {
        return read(doc.data(), "original", doc.data().path("size").asInt());
    }

    /** Store page and line boundaries with the parsed text. */
    static byte[] encode(List<Chunk> chunks) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(2);
            for (var chunk : chunks) {
                out.writeInt(chunk.page());
                out.writeInt(chunk.startLine());
                out.writeInt(chunk.endLine());
                out.writeUTF(chunk.heading());
                out.writeBoolean(chunk.table());
                var body = chunk.text().getBytes(StandardCharsets.UTF_8);
                out.writeInt(body.length);
                out.write(body);
            }
        }
        return bytes.toByteArray();
    }

    List<Entry> entries(KnowledgeStore.Base base, KnowledgeStore.Doc doc) throws Exception {
        var entries = entries(doc);
        var active = KnowledgeProcessing.active(base, doc);
        if (doc.image() && active.has("caption")) {
            var description = resources.decrypt(active.path("caption").asText(),
                    "knowledge:" + active.path("generation").asText());
            var item = entries.get(0);
            return List.of(new Entry(doc.id(), item.filename(),
                    new Chunk(0, 0, 1, 1, item.chunk().heading(), description)));
        }
        return entries;
    }

    List<Entry> entries(KnowledgeStore.Doc doc) throws Exception {
        var data = doc.data();
        var bytes = read(data, "index", data.path("indexBytes").asInt());
        var entries = new ArrayList<Entry>();
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int format = in.readInt();
            if (format != 1 && format != 2) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            for (int n = 0; n < data.path("chunkCount").asInt(); n++) {
                int page = in.readInt(), start = in.readInt(), end = in.readInt();
                String heading = in.readUTF();
                boolean table = format == 2 && in.readBoolean();
                String text;
                if (format == 1) text = in.readUTF();
                else {
                    int length = in.readInt();
                    if (length < 1 || length > in.available() || length > 3 * MAX_EXTRACTED_CHARS)
                        throw fail(409, "KNOWLEDGE_INDEX_INVALID");
                    text = new String(in.readNBytes(length), StandardCharsets.UTF_8);
                }
                var chunk = new Chunk(n, page, start, end, heading, text, table);
                entries.add(new Entry(doc.id(), data.path("name").asText(), chunk));
            }
            if (in.read() != -1) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        } catch (IOException | IllegalArgumentException bad) {
            throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        }
        return entries;
    }
}
