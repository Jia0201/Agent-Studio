package io.agentstudio.platform.execution;

import com.sun.net.httpserver.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFileAccess;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.transport.HttpApi;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Internal service credential broker. Browser credentials are never accepted. */
public final class InternalModelAccess implements HttpHandler {
    private final ExecutionResources resources;
    private final CompiledSnapshots snapshots;
    private final ServiceOrigins origins;
    private final byte[] authorization;
    private static final ContractValidator KNOWLEDGE =
            new ContractValidator("model-knowledge.v1.schema.json");
    private ExecutionLinks execution;
    private SessionFiles files;

    public InternalModelAccess sessionFiles(SessionFiles files) {
        this.files = files;
        return this;
    }

    public InternalModelAccess knowledge(ExecutionLinks execution) {
        this.execution = execution;
        return this;
    }

    public InternalModelAccess(Resources resources, String token) {
        this(resources, token, new ServiceOrigins(java.util.Map.of()));
    }

    public InternalModelAccess(Resources resources, String token, ServiceOrigins origins) {
        this.origins = origins;
        if (token == null || token.length() < 32)
            throw new IllegalArgumentException("Model resolver service token required");
        this.resources = new ExecutionResources(resources);
        this.snapshots = new CompiledSnapshots(resources.db);
        authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void handle(HttpExchange exchange) throws java.io.IOException {
        int status = 200;
        Object response;
        try {
            String received = exchange.getRequestHeaders().getFirst("Authorization");
            if (received == null || exchange.getRequestHeaders().get("Authorization").size() != 1
                    || exchange.getRequestURI().getRawQuery() != null
                    || !MessageDigest.isEqual(
                            authorization, received.getBytes(StandardCharsets.UTF_8))
                    || !origins.acceptsModelCaller(exchange.getRemoteAddress().getAddress()))
                throw new ConfigurationStore.Failure(401, "UNAUTHENTICATED");
            response = resolve(exchange);
        } catch (ConfigurationStore.Failure failure) {
            status = failure.status;
            response = java.util.Map.of("error", failure.getMessage());
        } catch (Exception failure) {
            status = 503;
            response = java.util.Map.of("error", SessionFileAccess.PATH.equals(exchange.getRequestURI().getPath())
                    ? "SESSION_FILE_UNAVAILABLE" : "MODEL_CREDENTIAL_UNAVAILABLE");
        }
        byte[] bytes =
                response instanceof byte[] raw
                        ? raw
                        : ConfigurationStore.JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private Object resolve(HttpExchange exchange) throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (SessionFileAccess.PATH.equals(path)) {
            if (files == null || !path.equals(exchange.getRequestURI().getRawPath())
                    || !exchange.getRequestMethod().equals("POST"))
                throw new ConfigurationStore.Failure(404, "NOT_FOUND");
            return SessionFileAccess.execute(files, HttpApi.body(exchange, 400 * 1024));
        }
        boolean context = execution != null && exchange.getRequestMethod().equals("POST")
                && path.matches("/internal/agent-models/[a-f0-9]{64}/knowledge");
        if (!context && (!exchange.getRequestMethod().equals("GET")
                || !path.matches("/internal/agent-models/[a-f0-9]{64}(/pin)?")))
            throw new ConfigurationStore.Failure(404, "NOT_FOUND");
        String fingerprint = path.substring("/internal/agent-models/".length()).split("/")[0];
        String encoded = snapshots.model(fingerprint);
        if (encoded == null) throw new ConfigurationStore.Failure(404, "MODEL_PIN_NOT_FOUND");
        if (context) {
            var bytes = exchange.getRequestBody().readNBytes(513);
            if (bytes.length > 512)
                throw new ConfigurationStore.Failure(400, "INVALID_KNOWLEDGE_TURN");
            var input = ConfigurationStore.JSON.reader()
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            if (!KNOWLEDGE.valid(input))
                throw new ConfigurationStore.Failure(400, "INVALID_KNOWLEDGE_TURN");
            return java.util.Map.of("context", execution.knowledge.resolve(
                    CompiledSnapshots.checkedPin(fingerprint, encoded), input));
        } else if (path.endsWith("/pin")) {
            CompiledSnapshots.checkedPin(fingerprint, encoded);
            return encoded.getBytes(StandardCharsets.UTF_8);
        } else {
            var pin = CompiledSnapshots.checkedPin(fingerprint, encoded);
            if (!pin.path("credentialRef").asText().equals("platform-version"))
                throw new ConfigurationStore.Failure(404, "MODEL_PIN_NOT_FOUND");
            return java.util.Map.of(
                    "apiKey", resources.credential(pin), "fingerprint", fingerprint);
        }
    }
}
