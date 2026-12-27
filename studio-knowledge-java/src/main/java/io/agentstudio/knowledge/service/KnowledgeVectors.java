package io.agentstudio.knowledge.service;

import static io.agentstudio.contracts.KnowledgeProtocol.MAX_VECTOR_LANES;
import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.knowledge.service.KnowledgeStore.Doc;

import java.io.*;
import java.util.*;

/** Encrypted per-generation fallback, also usable before the ES connection is provisioned. */
final class KnowledgeVectors {
    private final Map<String, float[][]> cache = new LinkedHashMap<>(16, 0.75f, true);
    private long bytes;

    static float[] unit(float[] vector) {
        if (vector == null || vector.length < 1 || vector.length > 4096)
            throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        double sum = 0;
        for (float v : vector) sum += (double) v * v;
        if (!Double.isFinite(sum) || sum == 0) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
        float[] normalized = new float[vector.length];
        double length = Math.sqrt(sum);
        for (int i = 0; i < vector.length; i++) normalized[i] = (float) (vector[i] / length);
        return normalized;
    }

    void write(io.agentstudio.contracts.KnowledgeProtocol.Callback callback, ObjectNode state, List<float[]> vectors) throws Exception {
        int dims = vectors.get(0).length;
        if ((long) vectors.size() * dims * 4 > 32L * 1024 * 1024) throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
        var raw = new ByteArrayOutputStream(vectors.size() * dims * 4);
        try (var out = new DataOutputStream(raw)) {
            for (var vector : vectors) {
                if (vector.length != dims) throw fail(502, "KNOWLEDGE_MODEL_RESPONSE");
                for (float value : vector) out.writeFloat(value);
            }
        }
        state.put("dimensions", dims).put("vectorBytes", raw.size());
        callback.call("write-vectors", JSON.createObjectNode().put("dimensions", dims).put("lanes", state.path("lanes").asInt(1)).put("content", raw.toByteArray()));
    }

    float[][] read(KnowledgeProcessing request, Doc file, JsonNode state) throws Exception {
        String generation = file.version() + ":" + state.path("generation").asText();
        synchronized (cache) {
            var saved = cache.get(generation);
            if (saved != null) return saved;
        }
        int lanes = state.path("lanes").asInt(1);
        int count = file.data().path("chunkCount").asInt() * lanes, dimensions = state.path("dimensions").asInt();
        if (dimensions < 1 || dimensions > 4096 || count < 1 || lanes < 1 || lanes > MAX_VECTOR_LANES || count > 2048 * lanes
                || state.path("vectorBytes").asInt() != dimensions * count * 4)
            throw fail(409, "KNOWLEDGE_INDEX_INVALID");
        var data = request.read(file, count * dimensions * 4);
        var result = new float[count][dimensions];
        try (var stream = new DataInputStream(new ByteArrayInputStream(data))) {
            for (var vector : result)
                for (int i = 0; i < vector.length; i++) vector[i] = stream.readFloat();
        }
        synchronized (cache) {
            if (cache.put(generation, result) == null) bytes += data.length;
            while (bytes > 64L * 1024 * 1024 || cache.size() > 256) {
                var removed = cache.remove(cache.keySet().iterator().next());
                bytes -= (long) removed.length * removed[0].length * 4;
            }
        }
        return result;
    }
}
