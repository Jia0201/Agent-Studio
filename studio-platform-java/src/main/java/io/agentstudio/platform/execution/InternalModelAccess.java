package io.agentstudio.platform.execution;

import com.sun.net.httpserver.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.InternalToolAccess;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFileAccess;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.transport.HttpApi;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Internal service credential broker. Browser credentials are never accepted. */
public final class InternalModelAccess implements HttpHandler {
    private final ExecutionResources resources;
    private final InternalToolAccess tools;
    private final io.agentstudio.platform.resources.WorkspaceTools directory;
    private static final ContractValidator TOOLS = new ContractValidator("workspace-tools.v1.schema.json");
    private final CompiledSnapshots snapshots;
    private final ServiceOrigins origins;
    private final byte[] authorization;
    private final ServiceOrigins nativeOrigins;
    private final byte[] nativeAuthorization;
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
        this(resources, token, origins, null, null);
    }

    public InternalModelAccess(Resources resources, String token, ServiceOrigins origins,
            String nativeToken, ServiceOrigins nativeOrigins) {
        this.origins = origins;
        if (token == null || token.length() < 32)
            throw new IllegalArgumentException("Model resolver service token required");
        if ((nativeToken == null) != (nativeOrigins == null)
                || nativeToken != null && (origins.sessionMode() != SessionMode.EXECUTION
                        || nativeOrigins.sessionMode() != SessionMode.OFF
                        || !nativeToken.matches("[!-~]{32,4096}") || nativeToken.equals(token)))
            throw new IllegalArgumentException("Invalid managed model access");
        this.nativeOrigins = nativeOrigins;
        nativeAuthorization = nativeToken == null ? null
                : ("Bearer " + nativeToken).getBytes(StandardCharsets.UTF_8);
        this.resources = new ExecutionResources(resources);
        this.tools = new InternalToolAccess(resources);
        this.directory = new io.agentstudio.platform.resources.WorkspaceTools(resources);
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
                    || !authorized(exchange, received.getBytes(StandardCharsets.UTF_8)))
                throw new ConfigurationStore.Failure(401, "UNAUTHENTICATED");
            response = resolve(exchange);
        } catch (ConfigurationStore.Failure failure) {
            status = failure.status;
            response = java.util.Map.of("error", failure.getMessage());
        } catch (Exception failure) {
            status = 503;
            response = java.util.Map.of("error", switch (exchange.getRequestURI().getPath()) {
                case SessionFileAccess.PATH -> "SESSION_FILE_UNAVAILABLE";
                case InternalToolAccess.PATH -> "TOOL_EXECUTION_UNKNOWN";
                default -> "MODEL_CREDENTIAL_UNAVAILABLE";
            });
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

    private boolean authorized(HttpExchange exchange, byte[] received) {
        var peer = exchange.getRemoteAddress().getAddress();
        if (MessageDigest.isEqual(authorization, received))
            return !NativeToolTurns.PATH.equals(exchange.getRequestURI().getPath()) && origins.acceptsModelCaller(peer);
        // Never grant access to the gateway's session files with the data plane credential.
        if (nativeAuthorization == null || !MessageDigest.isEqual(nativeAuthorization, received))
            return false;
        String path = exchange.getRequestURI().getRawPath();
        boolean read = switch (exchange.getRequestMethod()) {
            case "GET" -> path.matches("/internal/agent-models/[a-f0-9]{64}(/pin)?");
            case "POST" -> NativeToolTurns.PATH.equals(path) || path.matches("/internal/agent-models/[a-f0-9]{64}/knowledge");
            default -> false;
        };
        return read && nativeOrigins.acceptsModelCaller(peer);
    }

    private Object resolve(HttpExchange exchange) throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (NativeToolTurns.PATH.equals(path) && execution != null
                && path.equals(exchange.getRequestURI().getRawPath()) && "POST".equals(exchange.getRequestMethod()))
            return execution.nativeToolCall(HttpApi.body(exchange, 128 * 1024));
        if (InternalToolAccess.PATH.equals(path)) {
            if (!path.equals(exchange.getRequestURI().getRawPath()) || !"POST".equals(exchange.getRequestMethod()))
                throw new ConfigurationStore.Failure(404, "NOT_FOUND");
            return tools.execute(HttpApi.body(exchange, 128 * 1024), files);
        }
        if (SessionFileAccess.PATH.equals(path)) {
            if (files == null || !path.equals(exchange.getRequestURI().getRawPath())
                    || !exchange.getRequestMethod().equals("POST"))
                throw new ConfigurationStore.Failure(404, "NOT_FOUND");
            return SessionFileAccess.execute(files, HttpApi.body(exchange, 400 * 1024));
        }
        boolean tool = exchange.getRequestMethod().equals("POST")
                && path.equals(exchange.getRequestURI().getRawPath())
                && path.matches("/internal/agent-models/[a-f0-9]{64}/workspace-tools");
        boolean context = execution != null && exchange.getRequestMethod().equals("POST")
                && path.equals(exchange.getRequestURI().getRawPath())
                && path.matches("/internal/agent-models/[a-f0-9]{64}/knowledge");
        if (!tool && !context && (!exchange.getRequestMethod().equals("GET")
                || !path.matches("/internal/agent-models/[a-f0-9]{64}(/pin|/credential)?")))
            throw new ConfigurationStore.Failure(404, "NOT_FOUND");
        String fingerprint = path.substring("/internal/agent-models/".length()).split("/")[0];
        // The scoped gateway already holds the verified model descriptor for this release.
        if (path.endsWith("/credential"))
            return java.util.Map.of("apiKey", resources.credentialByFingerprint(fingerprint),
                    "fingerprint", fingerprint);
        var model = snapshots.modelPin(fingerprint);
        if (model == null) throw new ConfigurationStore.Failure(404, "MODEL_PIN_NOT_FOUND");
        var pin = model.pin();
        if (tool) {
            var input = HttpApi.body(exchange, 4096);
            if (!TOOLS.valid(input)) throw new ConfigurationStore.Failure(400, "INVALID_WORKSPACE_QUERY");
            return directory.read(pin.path("source"), input);
        }
        if (context) {
            var bytes = exchange.getRequestBody().readNBytes(513);
            if (bytes.length > 512)
                throw new ConfigurationStore.Failure(400, "INVALID_KNOWLEDGE_TURN");
            var input = ConfigurationStore.JSON.reader()
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            if (!KNOWLEDGE.valid(input))
                throw new ConfigurationStore.Failure(400, "INVALID_KNOWLEDGE_TURN");
            return execution.knowledge.resolveContext(pin, input);
        } else if (path.endsWith("/pin")) {
            return model.encoded().getBytes(StandardCharsets.UTF_8);
        } else {
            if (!pin.path("credentialRef").asText().equals("platform-version"))
                throw new ConfigurationStore.Failure(404, "MODEL_PIN_NOT_FOUND");
            return java.util.Map.of(
                    "apiKey", resources.credential(pin), "fingerprint", fingerprint);
        }
    }
}
