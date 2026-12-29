package io.agentstudio.knowledge.service;

import static io.agentstudio.knowledge.KnowledgeSupport.JSON;
import static io.agentstudio.knowledge.KnowledgeSupport.fail;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;

import io.agentstudio.contracts.KnowledgeProtocol.Callback;

import okhttp3.*;
import okio.BufferedSink;

import java.io.IOException;
import java.net.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Outbound peer selected at startup. A ticket grants only one operation on one live snapshot. */
final class PlatformCallbacks implements AutoCloseable {
    private static final int LARGE = 72 * 1024 * 1024;
    private static final ObjectReader READER = JSON.readerFor(JsonNode.class)
            .with(JSON.getFactory().copy().setStreamReadConstraints(StreamReadConstraints.builder()
                    .maxStringLength(LARGE).maxNestingDepth(32).maxDocumentLength(LARGE).build()));
    private final String origin, authorization;
    private final OkHttpClient http;

    PlatformCallbacks(Map<String,String> config) {
        origin = config.get("STUDIO_PLATFORM_RESOURCE_URL");
        authorization = "Bearer " + config.get("STUDIO_KNOWLEDGE_SERVICE_TOKEN");
        int timeout = Integer.parseInt(config.get("STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS"));
        http = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .connectTimeout(3000, TimeUnit.MILLISECONDS).readTimeout(timeout, TimeUnit.MILLISECONDS)
                .callTimeout(timeout, TimeUnit.MILLISECONDS).followRedirects(false)
                .followSslRedirects(false).retryOnConnectionFailure(false).build();
    }

    Callback grant(String tenant, String space, String user, String ticket) {
        if (!UUID.fromString(ticket).toString().equals(ticket)) throw fail(403, "KNOWLEDGE_SCOPE_DENIED");
        return (operation, payload) -> {
            var data = JSON.writeValueAsBytes(payload);
            var body = new RequestBody() {
                @Override public MediaType contentType() { return MediaType.get("application/json"); }
                @Override public long contentLength() { return data.length; }
                @Override public boolean isOneShot() { return true; }
                @Override public void writeTo(BufferedSink sink) throws IOException { sink.write(data); }
            };
            var request = new Request.Builder().url(origin + "/internal/knowledge/" + operation)
                    .header("Accept-Encoding", "identity").header("Authorization", authorization)
                    .header("X-Studio-Tenant-Id", tenant)
                    .header("X-Studio-Space-Id", space).header("X-Studio-User-Id", user)
                    .header("X-Studio-Knowledge-Ticket", ticket).post(body).build();
            int max = Set.of("read-vectors", "image", "source", "entries", "restore").contains(operation) ? LARGE : 16 * 1024 * 1024;
            try (var response = http.newCall(request).execute()) {
                if (response.body() == null || !response.header("Content-Type", "").startsWith("application/json"))
                    throw fail(502, "KNOWLEDGE_PLATFORM_UNAVAILABLE");
                long size = response.body().contentLength();
                if (size < 1 || size > max) throw fail(502, "KNOWLEDGE_PLATFORM_UNAVAILABLE");
                JsonNode out = READER.readValue(response.body().byteStream());
                if (!out.isObject()) throw fail(502, "KNOWLEDGE_PLATFORM_UNAVAILABLE");
                if (response.code() == 200) return out;
                String code = out.path("code").asText();
                if (response.code() >= 400 && code.matches("KNOWLEDGE_[A-Z_]{1,72}"))
                    throw fail(response.code(), code);
                throw fail(502, "KNOWLEDGE_PLATFORM_UNAVAILABLE");
            } catch (IOException e) {
                throw fail(502, "KNOWLEDGE_PLATFORM_UNAVAILABLE");
            }
        };
    }

    @Override
    public void close() {
        http.dispatcher().cancelAll();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdown();
    }
}
