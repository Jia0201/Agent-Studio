package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.knowledge.engine.KnowledgeEngine.Chunk;
import io.agentstudio.platform.knowledge.engine.KnowledgeEngine.Entry;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SkillPackagesApi;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Encrypted immutable parts, each small enough to reuse the bounded platform blob transport. */
final class KnowledgeFiles {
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
                + data.path("objectId").asText()
                + "/"
                + part
                + "-"
                + i
                + ".bin";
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
                if (!Arrays.equals(cipher, blobs.get(key)))
                    throw new IOException("Readback failed");
            } catch (Exception unavailable) {
                if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                throw fail(503, "KNOWLEDGE_STORAGE_UNAVAILABLE");
            }
        }
    }

    private byte[] read(JsonNode data, String kind, int bytes) throws Exception {
        available();
        if (bytes < 1 || bytes > LIMIT) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        byte[] result = new byte[bytes];
        for (int offset = 0; offset < bytes; offset += PART) {
            String key = key(data, kind, offset / PART);
            byte[] content;
            try {
                content = blobs.get(key);
            } catch (Exception unavailable) {
                if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
                throw fail(503, "KNOWLEDGE_STORAGE_UNAVAILABLE");
            }
            if (content == null) throw fail(503, "KNOWLEDGE_STORAGE_UNAVAILABLE");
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
            out.writeInt(1);
            for (var chunk : chunks) {
                out.writeInt(chunk.page());
                out.writeInt(chunk.startLine());
                out.writeInt(chunk.endLine());
                out.writeUTF(chunk.heading());
                out.writeUTF(chunk.text());
            }
        }
        return bytes.toByteArray();
    }

    List<Entry> entries(KnowledgeStore.Doc doc) throws Exception {
        var data = doc.data();
        var bytes = read(data, "index", data.path("indexBytes").asInt());
        var entries = new ArrayList<Entry>();
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt() != 1) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            for (int n = 0; n < data.path("chunkCount").asInt(); n++) {
                var chunk =
                        new Chunk(
                                n,
                                in.readInt(),
                                in.readInt(),
                                in.readInt(),
                                in.readUTF(),
                                in.readUTF());
                entries.add(new Entry(doc.id(), data.path("name").asText(), chunk));
            }
            if (in.read() != -1) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        } catch (IOException | IllegalArgumentException bad) {
            throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        }
        return entries;
    }
}
