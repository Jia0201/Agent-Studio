package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.knowledge.KnowledgeService;
import io.agentstudio.platform.knowledge.KnowledgeService.Upload;
import io.agentstudio.contracts.KnowledgeProtocol;
import io.agentstudio.platform.transport.HttpApi;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Read only after authorization and admission to the bounded import pool. */
final class KnowledgeUpload {
    private static final int JSON_LIMIT = KnowledgeService.MAX_BASE64_CHARS + 8192;
    // Keep the enlarged Jackson string limit local to the compatibility endpoint.
    private static final ObjectReader LEGACY =
            JSON.readerFor(JsonNode.class)
                    .with(
                            JSON.getFactory()
                                    .copy()
                                    .setStreamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxDocumentLength(JSON_LIMIT)
                                                    .maxStringLength(
                                                            KnowledgeService.MAX_BASE64_CHARS)
                                                    .maxNestingDepth(6)
                                                    .build()))
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .without(JsonParser.Feature.AUTO_CLOSE_SOURCE);

    private KnowledgeUpload() {}

    static Upload read(HttpExchange exchange) throws Exception {
        var headers = exchange.getRequestHeaders();
        var types = headers.getOrDefault("Content-Type", List.of());
        boolean binary =
                types.size() == 1 && types.get(0).equalsIgnoreCase("application/octet-stream");
        if (!binary) HttpApi.requireJson(exchange);
        String rawLength = headers.getFirst("Content-Length");
        long length = -1;
        if (rawLength != null) {
            try {
                length = Long.parseLong(rawLength);
            } catch (NumberFormatException invalid) {
                throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            }
            if (length < 0) throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            if (length > (binary ? KnowledgeProtocol.FILE_BYTES : JSON_LIMIT))
                throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
        }
        var in = exchange.getRequestBody();
        if (!binary) {
            try {
                JsonNode value = LEGACY.readValue(in);
                if (value == null || !value.isObject()) throw fail(400, "JSON_OBJECT_REQUIRED");
                return new Upload(value, null);
            } catch (StreamConstraintsException limit) {
                throw fail(413, "KNOWLEDGE_FILE_TOO_LARGE");
            } catch (JsonProcessingException invalid) {
                throw fail(400, "INVALID_JSON");
            }
        }
        var fields =
                JSON.createObjectNode()
                        .put("name", metadata(exchange, "X-Knowledge-Name", 150))
                        .put("folder", metadata(exchange, "X-Knowledge-Folder", 180));
        if (headers.containsKey("X-Knowledge-Chunk-Mode"))
            fields.put("chunkMode", metadata(exchange, "X-Knowledge-Chunk-Mode", 16));
        if (headers.containsKey("X-Knowledge-Processing")) {
            try {
                JsonNode plan = LEGACY.readValue(metadata(exchange, "X-Knowledge-Processing", 3000));
                fields.set("processing", plan);
            } catch (JsonProcessingException invalid) {
                throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            }
        }
        if (headers.containsKey("X-Knowledge-Profile-Revision"))
            fields.put("profileRevision", metadata(exchange, "X-Knowledge-Profile-Revision", 18));
        if (length < 0)
            return new Upload(fields, in.readNBytes(KnowledgeProtocol.FILE_BYTES + 1));
        byte[] bytes = new byte[(int) length];
        if (in.readNBytes(bytes, 0, bytes.length) != bytes.length || in.read() != -1)
            throw fail(400, "KNOWLEDGE_FILE_INVALID");
        return new Upload(fields, bytes);
    }

    private static String metadata(HttpExchange exchange, String name, int max) {
        var values = exchange.getRequestHeaders().get(name);
        if (values == null && name.equals("X-Knowledge-Folder")) return "";
        if (values == null || values.size() != 1 || values.get(0).length() > max * 12)
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        try {
            String value =
                    URLDecoder.decode(values.get(0).replace("+", "%2B"), StandardCharsets.UTF_8);
            if (value.contains("\uFFFD") || value.length() > max)
                throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
            return value;
        } catch (IllegalArgumentException invalid) {
            throw fail(400, "KNOWLEDGE_INVALID_REQUEST");
        }
    }
}
