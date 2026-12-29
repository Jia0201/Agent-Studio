package io.agentstudio.platform.execution;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.compilation.CompiledTeamDefinition;
import io.agentstudio.contracts.GatewayTurnProtocol;
import io.agentstudio.platform.config.GatewaySocketSettings;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.SkillRuntimeFiles;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Transport to the complete official Service. There is no local Agent execution fallback. */
public final class OfficialServiceClient {
    private final URI base;
    private final ServiceOrigins origins;
    private final boolean scoped;

    boolean isolated() { return origins.isolatedSessions(); }
    boolean scoped() { return scoped; }
    boolean scopedGatewayConfigured() { return scoped && runtimeBase != null && internalToken != null; }
    SessionMode mode() { return origins.sessionMode(); }

    String managedBinding() {
        if (scoped || runtimeBase == null || dynamicTenant == null || !scopes.isArray() || !scopes.isEmpty())
            throw new IllegalArgumentException("Managed AgentScope requires per-owner native scopes");
        return base + "\n" + runtimeBase + "\n" + dynamicTenant;
    }
    private final String token;
    private final JsonNode scopes;
    private URI runtimeBase;
    private String internalToken;
    private String dynamicTenant;
    private Supplier<String> externalCredentials;
    private String verifiedToken;
    private String verifiedUser;
    private final RuntimePreparationState.Cache<JsonNode> stagedDefinitions;
    private final RuntimePreparationState.Locks stageLocks = new RuntimePreparationState.Locks(128);
    private final RuntimePreparationState.Locks provisionLocks =
            new RuntimePreparationState.Locks(128);
    private final RuntimePreparationState.Cache<Boolean> provisioned;

    private GatewayTurns turns;

    public OfficialServiceClient eventPort(int port) {
        return eventSettings(GatewaySocketSettings.forPort(port));
    }

    public OfficialServiceClient eventSettings(GatewaySocketSettings settings) {
        turns = new GatewayTurns(this, settings);
        return this;
    }

    boolean pushesTurns() { return scoped && turns != null; }

    GatewayTurnSocket connect(WorkspacePrincipal principal, JsonNode command, boolean submit, long deadline)
            throws Exception {
        if (!pushesTurns()) throw new ConfigurationStore.Failure(503, "STREAM_UNAVAILABLE");
        if (!GatewayTurnProtocol.validCommand(command))
            throw new GatewayTurns.Rejected(400, "INVALID_GATEWAY_TURN");
        var identity = runtimeBuilder(principal, "/api/turns/ws");
        if (submit) identity.header("Authorization", "Bearer " + bearer());
        var socket = GatewayTurnSocket.open(http, identity.GET().build(), turns.settings(), command, deadline);
        org.slf4j.LoggerFactory.getLogger(OfficialServiceClient.class)
                .info("gateway_socket command={}", submit ? "submit" : "subscribe");
        return socket;
    }

    JsonNode submitTurn(WorkspacePrincipal principal, String chatId, JsonNode turn) throws Exception {
        if (!chatId.matches("[A-Za-z0-9_-]{1,128}")) throw new IllegalArgumentException("Invalid chat");
        // The platform bootstrap configures this port unconditionally. Do not downgrade
        // a configured gateway to the legacy, standalone native transport.
        if (turns != null) return turns.submit(principal, chatId, turn);
        return request(principal, "POST", "/api/v1/chats/" + chatId + "/turns", turn);
    }

    TurnStream followTurn(WorkspacePrincipal owner, String session, String run, long after) {
        if (turns == null) throw new ConfigurationStore.Failure(503, "STREAM_UNAVAILABLE");
        return turns.follow(owner, session, run, after);
    }

    public OfficialServiceClient dynamicScopes(String tenant) {
        if (tenant == null || !tenant.matches("[A-Za-z0-9_-]{1,128}"))
            throw new IllegalArgumentException("Invalid official tenant");
        dynamicTenant = tenant;
        return this;
    }

    /** Use only externally granted per-owner namespaces. Never provision with the runtime identity. */
    public OfficialServiceClient preProvisionedScopes(String tenant, Supplier<String> credentials) {
        if (scoped || !scopes.isArray() || !scopes.isEmpty() || externalCredentials != null)
            throw new IllegalArgumentException("Expected dedicated native client");
        dynamicScopes(tenant);
        externalCredentials = Objects.requireNonNull(credentials);
        return this;
    }

    // A new login can replace the bearer, never the account. Validate with the control plane
    // before sending any business content. Never retry a request after a 401 or an uncertain write.
    private synchronized String bearer() throws Exception {
        if (externalCredentials == null) return token;
        String current = externalCredentials.get();
        if (current.equals(verifiedToken)) return current;
        if (verifiedUser == null && !current.equals(token))
            throw new ConfigurationStore.Failure(503, "AGENTSCOPE_NATIVE_UNAVAILABLE");
        var request = HttpRequest.newBuilder(base.resolve("/api/auth/me"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + current).GET().build();
        try {
            var result = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            JsonNode account;
            try (var input = result.body()) {
                if (result.statusCode() != 200)
                    throw new ConfigurationStore.Failure(503, "AGENTSCOPE_NATIVE_UNAVAILABLE");
                var bytes = input.readNBytes(16385);
                if (bytes.length > 16384)
                    throw new ConfigurationStore.Failure(503, "AGENTSCOPE_NATIVE_UNAVAILABLE");
                account = ConfigurationStore.JSON.reader()
                        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(bytes);
            }
            String user = account.path("userId").textValue();
            if (user == null || user.isBlank() || verifiedUser != null && !verifiedUser.equals(user)
                    || !account.path("isAdmin").isBoolean() || account.path("isAdmin").asBoolean()
                    || !account.path("roles").isArray() || account.path("roles").size() != 1
                    || !"user".equals(account.at("/roles/0").textValue()))
                throw new ConfigurationStore.Failure(503, "AGENTSCOPE_NATIVE_UNAVAILABLE");
            verifiedUser = user;
            verifiedToken = current;
            return current;
        } catch (IOException invalid) {
            // The provider response or parser diagnostics may contain private identity data.
            throw new ConfigurationStore.Failure(503, "AGENTSCOPE_NATIVE_UNAVAILABLE");
        }
    }

    private final HttpClient http =
            HttpClient.newBuilder()
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();

    public OfficialServiceClient(URI base, String token) {
        this(base, token, ConfigurationStore.JSON.createArrayNode());
    }

    public OfficialServiceClient(URI base, String token, JsonNode scopes) {
        this(base, token, scopes, 256);
    }

    OfficialServiceClient(URI base, String token, JsonNode scopes, int completedCacheCapacity) {
        // This convenience constructor is for callers connecting directly to the native service.
        this(base, token, scopes, completedCacheCapacity,
                new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", "off")));
    }

    public OfficialServiceClient(
            URI base,
            String token,
            JsonNode scopes,
            int completedCacheCapacity,
            ServiceOrigins origins) {
        this.origins = origins;
        this.scoped = origins.scopedSessions();
        this.base = origins.gateway(base);
        if (scoped && !"https".equals(base.getScheme())
                && !Set.of("localhost", "127.0.0.1").contains(base.getHost()))
            throw new IllegalArgumentException("Isolated gateway requires TLS");
        this.token = token;
        this.scopes = scopes;
        stagedDefinitions = new RuntimePreparationState.Cache<>(completedCacheCapacity);
        provisioned = new RuntimePreparationState.Cache<>(completedCacheCapacity);
    }

    public JsonNode scope(WorkspacePrincipal principal) throws Exception {
        for (var scope : scopes)
            if (principal.tenantId().equals(scope.path("tenantId").asText())
                    && principal.workspaceId().equals(scope.path("workspaceId").asText())
                    && (!scope.has("userId")
                            || principal.userId().equals(scope.path("userId").asText()))) {
                for (String key : List.of("officialTenant", "officialNamespace"))
                    if (!scope.path(key).asText().matches("[A-Za-z0-9_-]{1,128}"))
                        throw new IllegalArgumentException("Invalid official scope mapping");
                return scope;
            }
        if (dynamicTenant != null) {
            String namespace =
                    "studio-"
                            + ConfigurationStore.hash(
                                            principal.tenantId()
                                                    + "/"
                                                    + principal.workspaceId()
                                                    + "/"
                                                    + principal.userId())
                                    .substring(0, 48);
            return ConfigurationStore.JSON
                    .createObjectNode()
                    .put("officialTenant", dynamicTenant)
                    .put("officialNamespace", namespace)
                    .put("dynamic", true);
        }
        throw new ConfigurationStore.Failure(403, "OFFICIAL_SCOPE_NOT_PROVISIONED");
    }

    public OfficialServiceClient runtime(URI runtimeBase, String internalToken) {
        if (internalToken == null || internalToken.length() < 32)
            throw new IllegalArgumentException("Invalid internal official runtime configuration");
        this.runtimeBase = origins.dataplane(runtimeBase);
        if (scoped && (internalToken.equals(token) || !this.base.resolve("/").equals(this.runtimeBase.resolve("/"))))
            throw new IllegalArgumentException("Isolated control and event routes must share a gateway");
        this.internalToken = internalToken;
        return this;
    }

    private HttpRequest.Builder runtimeBuilder(WorkspacePrincipal principal, String path)
            throws Exception {
        if (runtimeBase == null)
            throw new ConfigurationStore.Failure(503, "OFFICIAL_EVIDENCE_NOT_CONFIGURED");
        var scope = scope(principal);
        // Trusted service-to-service identity, derived only after platform session ownership
        // checks.
        // Never forwarded from a browser/user-supplied identity header.
        return scoped(runtimeBase, path, principal)
                        .timeout(Duration.ofSeconds(30))
                        .header("X-Builder-Internal-Token", internalToken)
                        .header(
                                "X-Builder-Internal-User",
                                "namespace:"
                                        + scope.path("officialTenant").asText()
                                        + ":"
                                        + scope.path("officialNamespace").asText());
    }

    JsonNode runtimeHistory(WorkspacePrincipal principal, String sessionId, String after)
            throws Exception {
        return runtimeHistory(principal, sessionId, after, false);
    }

    JsonNode runtimeHistory(WorkspacePrincipal principal, String sessionId, String after, boolean replyPreview)
            throws Exception {
        return runtimeHistory(principal, sessionId, after, replyPreview, null);
    }

    JsonNode runtimeHistory(WorkspacePrincipal principal, String sessionId, String after,
            boolean replyPreview, String debugRun) throws Exception {
        String path = "/api/sessions/" + sessionId + "/events?after=";
        String options = (replyPreview ? "&reply_preview=true" : "") +
                (debugRun == null ? "" : "&debug_run=" + java.util.UUID.fromString(debugRun));
        if (!scoped) return runtimeRequest(principal, "GET", path + after + options, null);
        if (!mode().scopedId(sessionId))
            throw new ConfigurationStore.Failure(409, "SANDBOX_SESSION_MODE_MISMATCH");
        return GatewayEventHistory.read(after, true, (cursor, left, timeout) ->
                eventPage(runtimeBuilder(principal, path + cursor + options), true, left, timeout));
    }

    JsonNode controlHistory(WorkspacePrincipal principal, String sessionId, String after)
            throws Exception {
        String path = "/api/v1/sessions/" + sessionId + "/events?after=";
        if (!scoped)
            return request(principal, "GET", path + after + "&limit=200", null).path("events");
        if (!mode().scopedId(sessionId))
            throw new ConfigurationStore.Failure(409, "SANDBOX_SESSION_MODE_MISMATCH");
        var scope = scope(principal);
        provision(scope);
        return GatewayEventHistory.read(after, false, (cursor, left, timeout) -> {
            var target = scopedPath(path + cursor + "&limit=200", scope, null);
            var request = scoped(base, target, principal).header("Authorization", "Bearer " + bearer());
            return eventPage(request, false, left, timeout);
        });
    }

    private GatewayEventHistory.Page eventPage(
            HttpRequest.Builder builder, boolean runtime, int left, Duration timeout) throws Exception {
        var request = builder.header("Content-Type", "application/json").timeout(timeout).GET().build();
        var output = new java.io.ByteArrayOutputStream();
        long started = System.nanoTime();
        int status = 0;
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk ->
                    chunk.ifPresent(bytes -> {
                        int allowance = left + 1 - output.size();
                        if (allowance > 0) output.write(bytes, 0, Math.min(allowance, bytes.length));
                    })));
            status = response.statusCode();
            if (status != 200)
                throw new ConfigurationStore.Failure(
                        502, (runtime ? "OFFICIAL_RUNTIME_HTTP_" : "OFFICIAL_SERVICE_HTTP_") + status);
            if (output.size() > left) throw GatewayEventHistory.limit();
            return new GatewayEventHistory.Page(
                    output.toByteArray(), response.headers().allValues(GatewayEventHistory.NEXT));
        } finally {
            observation(runtime ? "runtime" : "control", "GET", request.uri().getPath(), status, started);
        }
    }

    public JsonNode runtimeRequest(
            WorkspacePrincipal principal, String method, String path, JsonNode body)
            throws Exception {
        var request =
                runtimeBuilder(principal, path)
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofByteArray(
                                                ConfigurationStore.JSON.writeValueAsBytes(body)))
                        .build();
        long started = System.nanoTime();
        int status = 0;
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            status = response.statusCode();
            if (status < 200 || status >= 300)
                throw new ConfigurationStore.Failure(502, "OFFICIAL_RUNTIME_HTTP_" + status);
            return ConfigurationStore.JSON.readTree(response.body());
        } finally {
            observation("runtime", method, path, status, started);
        }
    }

    public JsonNode request(WorkspacePrincipal principal, String method, String path, JsonNode body)
            throws Exception {
        return request(principal, method, path, body, ApplicationRuntime.AGENTSCOPE);
    }

    JsonNode request(WorkspacePrincipal principal, String method, String path, JsonNode body,
            ApplicationRuntime runtime) throws Exception {
        return request(principal, method, path, body, runtime, null);
    }

    JsonNode request(WorkspacePrincipal principal, String method, String path, JsonNode body,
            ApplicationRuntime runtime, String registrationEpoch) throws Exception {
        return request(principal, method, path, body, runtime, registrationEpoch, null);
    }

    JsonNode request(WorkspacePrincipal principal, String method, String path, JsonNode body,
            ApplicationRuntime runtime, String registrationEpoch, BuiltinAgent builtin) throws Exception {
        var scope = scope(principal);
        String target = scopedPath(path, scope, body);
        if (externalCredentials == null) provision(scope);
        if (method.equals("POST") && path.equals("/api/v1/agents") && body != null) {
            var copied = (com.fasterxml.jackson.databind.node.ObjectNode) body.deepCopy();
            var definition =
                    (com.fasterxml.jackson.databind.node.ObjectNode) copied.path("definition");
            if (definition.has("_studioMemorySnapshot"))
                throw new ConfigurationStore.Failure(422, "MEMORY_PROJECTION_REQUIRED");
            // Official resource IDs belong to their namespace. Never reuse another tenant's
            // environment/vault.
            if (scoped || scope.path("dynamic").asBoolean()) {
                definition.remove("defaultEnvironmentId");
                definition.putArray("defaultVaultIds");
            }
            boolean builder = copied.path("agentKey").asText().matches("studio-builder-[a-f0-9]{64}");
            if (builder != (builtin != null) || (builder && !builtin.matchesCompiled(definition)))
                throw new ConfigurationStore.Failure(422, "BUILDER_DEFINITION_MISMATCH");
            if (builtin != null && builtin.inlineFiles()) {
                if (!scoped) throw new ConfigurationStore.Failure(503, "AGENT_GATEWAY_UNAVAILABLE");
                definition.set("definitionFiles", builtin.registrationFiles(definition));
                SkillRuntimeFiles.definitionBudget(definition);
            } else if (!definition.path("definitionFiles").isEmpty())
                copied.set("definition", stageDefinition(principal, definition, runtime, builder, registrationEpoch));
            body = copied;
        }
        boolean selecting = path.startsWith("/api/workspaces") || method.equals("POST")
                && (path.equals("/api/v1/agents") || path.equals("/api/v1/chats"));
        var response = request(method, target, body, selecting ? runtime : null, principal);
        if ("POST".equals(method) && "/api/v1/agents".equals(path) && body != null
                && builtin != null && !builtin.inlineFiles()) {
            for (String field : new String[]{"/definition/workspaceId", "/definition/workspaceBinding/version",
                    "/definition/workspaceBinding/digest"}) {
                if (!body.at(field).equals(response.at(field)))
                    throw new ConfigurationStore.Failure(502, "BUILDER_DEFINITION_MISMATCH");
            }
        }
        return response;
    }

    /**
     * Official CP workspaces are the source of published definitionFiles; unknown create fields are
     * ignored.
     */
    private JsonNode stageDefinition(WorkspacePrincipal principal, JsonNode definition,
            ApplicationRuntime runtime, boolean builder, String registrationEpoch)
            throws Exception {
        SkillRuntimeFiles.definitionBudget(definition);
        var validatedFiles = definition.path("definitionFiles").fields();
        while (validatedFiles.hasNext()) {
            var file = validatedFiles.next();
            if (!file.getValue().isTextual())
                throw new ConfigurationStore.Failure(422, "SKILL_FILE_NOT_AUTHORIZED");
            if (file.getKey().equals(BuiltinAgent.NO_MEMORY_FILE)) {
                if (!builder)
                    throw new ConfigurationStore.Failure(422, "BUILDER_DEFINITION_MISMATCH");
            } else if (file.getKey().equals(CompiledTeamDefinition.MODEL_ROLES)) {
                if (mode() != SessionMode.EXECUTION || builder
                        || !new io.agentstudio.contracts.ContractValidator("model-roles.v1.schema.json")
                                .valid(ConfigurationStore.JSON.readTree(file.getValue().textValue())))
                    throw new ConfigurationStore.Failure(422, "MODEL_ROLES_INVALID");
            } else if (file.getKey().equals(CompiledTeamDefinition.COMPLETION)) {
                // The compiler checks grants and the gateway revalidates the frozen lead's policy.
                if (!scoped || builder || mode() != SessionMode.EXECUTION)
                    throw new ConfigurationStore.Failure(422, "INVALID_COMPLETION_POLICY");
                String raw = file.getValue().textValue();
                if (raw.length() > 8192) throw new ConfigurationStore.Failure(422, "INVALID_COMPLETION_POLICY");
                try {
                    JsonNode policy = ConfigurationStore.JSON.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(raw);
                    if (policy == null || !policy.isObject() || policy.isEmpty())
                        throw new ConfigurationStore.Failure(422, "INVALID_COMPLETION_POLICY");
                } catch (IOException invalid) {
                    throw new ConfigurationStore.Failure(422, "INVALID_COMPLETION_POLICY");
                }
            } else if (file.getKey().equals("studio/harnessCompaction.json")
                    || file.getKey().equals("studio/adkCompaction.json")
                    || file.getKey().equals("studio/piCompaction.json")) {
                if (mode() != SessionMode.EXECUTION || builder)
                    throw new ConfigurationStore.Failure(422, "NATIVE_COMPACTION_UNSUPPORTED");
            } else if (file.getKey().equals("studio/skill-scripts.json")) {
                if (!scoped || builder)
                    throw new ConfigurationStore.Failure(422, "SKILL_FILE_NOT_AUTHORIZED");
            } else if (file.getKey().equals(OfficialMemoryProjection.FILE)) {
                JsonNode manifest;
                try {
                    manifest = ConfigurationStore.JSON.readTree(file.getValue().asText());
                } catch (Exception invalid) {
                    throw new ConfigurationStore.Failure(422, "MEMORY_MANIFEST_INVALID");
                }
                OfficialMemoryProjection.validateManifest(
                        manifest, definition.path("defaultMemoryStoreIds"));
            } else if (!file.getKey().equals(CompiledTeamDefinition.FILE)) {
                if (!file.getKey().matches("skills/[A-Za-z][A-Za-z0-9_-]{0,79}/.+"))
                    throw new ConfigurationStore.Failure(422, "SKILL_FILE_NOT_AUTHORIZED");
                String relative = file.getKey().substring(file.getKey().indexOf('/', 7) + 1);
                try {
                    SkillRuntimeFiles.path(file.getKey().split("/", 3)[1]);
                    SkillRuntimeFiles.path(relative);
                } catch (Exception invalid) {
                    throw new ConfigurationStore.Failure(422, "SKILL_FILE_NOT_AUTHORIZED");
                }
            }
        }
        var scope = scope(principal);
        String actor = scoped ? principal.tenantId() + "/" + principal.workspaceId() + "/"
                + principal.userId() + "/" : "";
        // The isolated gateway keeps its file workspaces in the same registry as the agent.
        // A new process needs fresh workspace IDs even if the definition itself is unchanged.
        String generation = scoped && registrationEpoch != null ? registrationEpoch + "/" : "";
        String key = ConfigurationStore.hash(generation + actor + runtime.id + "/" + scope + "/" + definition);
        synchronized (stageLocks.forKey(key)) {
            var cached = stagedDefinitions.get(key);
            if (cached != null) return cached;
            var input =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("name", definition.path("name").asText());
            for (String field : List.of("tools", "mcpServers", "skills"))
                input.set(field, definition.path(field));
            var workspace = request(principal, "POST", "/api/workspaces", input, runtime);
            String id = workspace.path("id").asText();
            if (!id.matches("[A-Za-z0-9_-]{1,128}"))
                throw new ConfigurationStore.Failure(502, "OFFICIAL_WORKSPACE_ID_MISSING");
            String path = "/api/workspaces/" + id;
            request(
                    principal,
                    "PUT",
                    path + "/file",
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("path", "AGENTS.md")
                            .put("content", definition.path("system").asText()), runtime);
            var files = definition.path("definitionFiles").fields();
            while (files.hasNext()) {
                var file = files.next();
                request(
                        principal,
                        "PUT",
                        path + "/file",
                        ConfigurationStore.JSON
                                .createObjectNode()
                                .put("path", file.getKey())
                                .put("content", file.getValue().asText()), runtime);
            }
            var published =
                    request(
                            principal,
                            "POST",
                            path + "/publish",
                            ConfigurationStore.JSON.createObjectNode(), runtime);
            if (published.path("version").asInt() < 1
                    || published.path("digest").asText().isBlank())
                throw new ConfigurationStore.Failure(502, "OFFICIAL_WORKSPACE_PUBLICATION_INVALID");
            var result = (com.fasterxml.jackson.databind.node.ObjectNode) definition.deepCopy();
            result.remove("definitionFiles");
            result.put("workspaceId", id);
            result.putObject("workspaceBinding")
                    .put("version", published.path("version").asInt())
                    .put("digest", published.path("digest").asText())
                    .putArray("overrides");
            stagedDefinitions.put(key, result);
            return result;
        }
    }

    private void provision(JsonNode scope) throws Exception {
        if (!scope.path("dynamic").asBoolean()) return;
        String namespace = scope.path("officialNamespace").asText();
        synchronized (provisionLocks.forKey(namespace)) {
            if (Boolean.TRUE.equals(provisioned.get(namespace))) return;
            try {
                request("GET", "/api/v1/namespaces/" + namespace, null);
            } catch (ConfigurationStore.Failure missing) {
                if (!missing.getMessage().equals("OFFICIAL_SERVICE_HTTP_404")) throw missing;
                try {
                    request(
                            "POST",
                            "/api/v1/namespaces",
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", namespace)
                                    .put("displayName", "Agent Studio"));
                } catch (ConfigurationStore.Failure concurrent) {
                    if (!concurrent.getMessage().equals("OFFICIAL_SERVICE_HTTP_409"))
                        throw concurrent;
                    request("GET", "/api/v1/namespaces/" + namespace, null);
                }
            }
            provisioned.put(namespace, true);
        }
    }

    private String scopedPath(String path, JsonNode scope, JsonNode body) {
        String tenant = scope.path("officialTenant").asText();
        String namespace = scope.path("officialNamespace").asText();
        if (externalCredentials != null && (path.matches(".*[?&](?:tenant|namespace)(?:[=&].*)?")
                || body != null && (body.has("tenant") && !tenant.equals(body.path("tenant").textValue())
                || body.has("namespace") && !namespace.equals(body.path("namespace").textValue()))))
            throw new ConfigurationStore.Failure(403, "OFFICIAL_SCOPE_NOT_PROVISIONED");
        return path + (path.contains("?") ? "&" : "?") + "tenant=" + tenant + "&namespace=" + namespace;
    }

    public java.io.InputStream stream(WorkspacePrincipal principal, String path) throws Exception {
        var request =
                scoped(base, scopedPath(path, scope(principal), null), principal)
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + bearer())
                        .header("Accept", "text/event-stream")
                        .GET()
                        .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new ConfigurationStore.Failure(502, "OFFICIAL_EVENT_STREAM_UNAVAILABLE");
        }
        return response.body();
    }

    public JsonNode request(String method, String path, JsonNode body) throws Exception {
        return request(method, path, body, null, null);
    }

    /** This read is always scoped, even when the gateway runs without session isolation. */
    JsonNode agentGatewayPolicy(WorkspacePrincipal owner) {
        if (owner == null || externalCredentials != null || token == null || token.isBlank()
                || !"https".equals(base.getScheme()) && !Set.of("localhost", "127.0.0.1").contains(base.getHost()))
            throw new ConfigurationStore.Failure(503, "AGENT_GATEWAY_UNAVAILABLE");
        String path = "/internal/isolated/api/v1/gateway-policy";
        long started = System.nanoTime();
        int status = 0;
        try {
            var timeout = Duration.ofSeconds(5);
            var request = HttpRequest.newBuilder(base.resolve(path))
                    .timeout(timeout)
                    .header("Authorization", "Bearer " + token)
                    .header("X-Studio-Owner", String.join("/", owner.tenantId(), owner.workspaceId(), owner.userId()))
                    .header("Accept", "application/json")
                    .GET().build();
            // The public policy includes at most 100 origins of up to 300 characters each.
            int limit = 64 * 1024;
            var output = new java.io.ByteArrayOutputStream();
            var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk ->
                    chunk.ifPresent(bytes -> {
                        if (bytes.length > limit - output.size()) throw new IllegalArgumentException();
                        output.writeBytes(bytes);
                    })));
            try {
                var response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                status = response.statusCode();
                String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0];
                if (status == 200 && "application/json".equalsIgnoreCase(type.strip())) {
                    JsonNode policy = ConfigurationStore.JSON.reader()
                            .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(output.toByteArray());
                    if (policy != null && policy.isObject() && !containsCredential(policy)) return policy;
                }
            } finally {
                if (!pending.isDone()) pending.cancel(true);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception invalid) {
            // Invalid responses, status bodies and transport diagnostics must never reach the browser.
        } finally {
            observation("control", "GET", path, status, started);
        }
        throw new ConfigurationStore.Failure(503, "AGENT_GATEWAY_UNAVAILABLE");
    }

    private boolean containsCredential(JsonNode policy) {
        // Origins contain normalized hostnames. Also reject a credential embedded in a host label.
        String text = policy.toString().toLowerCase(Locale.ROOT);
        return text.contains(token.toLowerCase(Locale.ROOT))
                || internalToken != null && text.contains(internalToken.toLowerCase(Locale.ROOT));
    }

    /** Admin operations use the scoped control plane only, never the event or native client. */
    JsonNode contextCompaction(WorkspacePrincipal owner, JsonNode update) {
        if (mode() != SessionMode.EXECUTION || owner == null)
            throw new ConfigurationStore.Failure(503, "HOOK_RUNTIME_UNAVAILABLE");
        String path = "/api/v1/hooks/context-compaction";
        String method = update == null ? "GET" : "PUT";
        long started = System.nanoTime();
        int status = 0;
        try {
            // The gateway derives tenant and workspace from X-Studio-Owner. No namespace query.
            var builder = scoped(base, path, owner).timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + bearer())
                    .header("Accept", "application/json");
            if (update != null)
                builder.header("Content-Type", "application/json").PUT(
                        HttpRequest.BodyPublishers.ofByteArray(ConfigurationStore.JSON.writeValueAsBytes(update)));
            int limit = 64 * 1024;
            var output = new java.io.ByteArrayOutputStream();
            var response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk ->
                    chunk.ifPresent(bytes -> {
                        int allowance = limit + 1 - output.size();
                        if (allowance > 0) output.write(bytes, 0, Math.min(allowance, bytes.length));
                    })));
            status = response.statusCode();
            if (output.size() > limit) throw new IOException();
            JsonNode body = ConfigurationStore.JSON.reader()
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(output.toByteArray());
            if (body != null && body.isObject()) {
                if (status == 200) return body;
                String code = body.path("error").textValue();
                if (status == 503 && "HOOK_STORAGE_UNAVAILABLE".equals(code)
                        || update != null && (status == 409 && "HOOK_REVISION_CONFLICT".equals(code)
                                || status == 400 && "HOOK_CONFIG_INVALID".equals(code)))
                    throw new ConfigurationStore.Failure(status, code);
            }
        } catch (ConfigurationStore.Failure known) {
            throw known;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception invalid) {
            // Transport and parser details may contain sensitive data.
        } finally {
            observation("control", method, path, status, started);
        }
        throw new ConfigurationStore.Failure(503, "HOOK_RUNTIME_UNAVAILABLE");
    }

    private HttpRequest.Builder scoped(URI origin, String path, WorkspacePrincipal principal) {
        if (externalCredentials != null && (principal == null || path.contains("..") || path.contains("%")
                || path.contains("#") || !path.matches("/api/(?:v1/(?:agents|chats|sessions)|workspaces|memory-stores|sessions)(?:[/?].*)?")))
            throw new ConfigurationStore.Failure(403, "OFFICIAL_SCOPE_NOT_PROVISIONED");
        if (!scoped) return HttpRequest.newBuilder(origin.resolve(path));
        if (!path.startsWith("/api/") || path.contains("..") || path.contains("%"))
            throw new ConfigurationStore.Failure(400, "INVALID_ISOLATED_PATH");
        var builder = HttpRequest.newBuilder(origin.resolve("/internal/isolated" + path));
        if (principal != null)
            builder.header("X-Studio-Owner", principal.tenantId() + "/" + principal.workspaceId()
                    + "/" + principal.userId());
        return builder;
    }

    private JsonNode request(String method, String path, JsonNode body, ApplicationRuntime runtime,
            WorkspacePrincipal owner)
            throws Exception {
        var builder =
                scoped(base, path, owner)
                        .timeout(Duration.ofSeconds(75))
                        .header("Authorization", "Bearer " + bearer())
                        .header("Content-Type", "application/json");
        // The gateway understands this header. The original direct control plane keeps its body.
        if (runtime != null) builder.header("X-Studio-Agent-Runtime", runtime.id);
        long started = System.nanoTime();
        int status = 0;
        try {
            var response =
                    http.send(
                            builder.method(
                                            method,
                                            body == null
                                                    ? HttpRequest.BodyPublishers.noBody()
                                                    : HttpRequest.BodyPublishers.ofByteArray(
                                                            ConfigurationStore.JSON
                                                                    .writeValueAsBytes(body)))
                                    .build(),
                            HttpResponse.BodyHandlers.ofByteArray());
            status = response.statusCode();
            if (scoped && status == 503) {
                JsonNode error = ConfigurationStore.JSON.readTree(response.body());
                String code = error == null ? "" : error.path("error").asText("");
                if (code.matches("SANDBOX_[A-Z_]{1,64}"))
                    throw new ConfigurationStore.Failure(503, code);
            }
            if (status < 200 || status >= 300)
                throw new ConfigurationStore.Failure(
                        status == 409 ? 409 : 502, "OFFICIAL_SERVICE_HTTP_" + status);
            return ConfigurationStore.JSON.readTree(response.body());
        } finally {
            observation("control", method, path, status, started);
        }
    }

    int stagedDefinitionCacheSize() {
        return stagedDefinitions.size();
    }

    int provisionedNamespaceCacheSize() {
        return provisioned.size();
    }

    private static void observation(
            String component, String method, String path, int status, long started) {
        // No headers, credentials, query strings, prompt or response bodies in operational logs.
        org.slf4j.LoggerFactory.getLogger(OfficialServiceClient.class).info(
                "official_request component={} method={} status={} durationMs={}",component,method,status,(System.nanoTime()-started)/1_000_000);
    }
}
