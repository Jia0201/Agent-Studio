package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.ExecutionResources.BuilderModel;
import io.agentstudio.platform.resources.PythonAnalysis;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Compiles, registers and pins fixed agent definitions against the selected runtime gateway. */
final class RuntimeRegistrar {
    record GatewayPin(String id, String version, String reference) {
        @Override public String toString() { return "GatewayPin[redacted]"; }
    }

    // The grant is process-local. Never put it into a release, session link or API response.
    record Prepared(JsonNode receipt, String epoch, String reference) {
        Prepared(JsonNode receipt, String epoch) { this(receipt, epoch, null); }
        @Override public String toString() { return "Prepared[redacted]"; }
    }

    enum Preparation { RELEASE, BUILDER, SESSION, DEBUG, DEFERRED_DEBUG }

    private static final RuntimePreparationState.Locks PREPARATION_LOCKS =
            new RuntimePreparationState.Locks(128);

    private final Map<String, Integer> debugVersions = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Integer> entry) {
                    return size() > 512;
                }
            });
    private final RuntimePreparationState.Cache<GatewayPin> frozen = new RuntimePreparationState.Cache<>(512);
    private final RuntimePreparationState.Cache<Prepared> loadedRoles = new RuntimePreparationState.Cache<>(512);

    final ExperienceRegistrations experiences = new ExperienceRegistrations();
    private final Jdbc db;
    private final ConfigurationStore configurations;
    private final DefinitionCompiler compiler;
    private final OfficialServiceClient official;
    private final ExecutionRouting routing;
    private OfficialMemoryProjection memoryProjection;

    RuntimeRegistrar(
            Jdbc db,
            ConfigurationStore configurations,
            DefinitionCompiler compiler,
            OfficialServiceClient official,
            ExecutionRouting routing) {
        this.db = db;
        this.configurations = configurations;
        this.compiler = compiler;
        this.official = official;
        this.routing = routing;
    }

    void memoryProjection(OfficialMemoryProjection projection) {
        this.memoryProjection = projection;
    }

    void invalidateDebugPin(String debugPin) {
        debugVersions.remove(debugPin);
    }

    JsonNode prepareConfigurationFor(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            JsonNode supplied,
            boolean nativeToolsEnabled)
            throws Exception {
        var saved =
                configurations.get(
                        resourcePrincipal,
                        supplied.path("id").asText(),
                        Long.valueOf(supplied.path("revision").asText()));
        if (!saved.path("contentSha256").equals(supplied.path("contentSha256")))
            throw new ConfigurationStore.Failure(409, "CONFIGURATION_VERSION_MISMATCH");
        return prepareStored(resourcePrincipal, principal, saved, nativeToolsEnabled);
    }

    JsonNode prepareStored(WorkspacePrincipal resourcePrincipal, WorkspacePrincipal principal,
            JsonNode saved, boolean nativeToolsEnabled) throws Exception {
        compiler.requireModelConnections(resourcePrincipal, saved);
        return register(resourcePrincipal, official.scoped() ? resourcePrincipal : principal,
                saved, Preparation.RELEASE, null, null, nativeToolsEnabled)
                .receipt();
    }

    JsonNode registerBuilder(WorkspacePrincipal principal, JsonNode saved, boolean nativeToolsEnabled,
            BuilderModel preparedModel) throws Exception {
        return register(principal, principal, saved, Preparation.BUILDER, null, null, nativeToolsEnabled, preparedModel)
                .receipt();
    }

    void preloadSaved(WorkspacePrincipal owner, JsonNode saved, boolean nativeToolsEnabled) {
        if (!official.scoped()) return;
        try {
            register(owner, owner, saved, Preparation.DEBUG, null, null, nativeToolsEnabled);
        } catch (Exception unavailable) {
            // The commit already succeeded. On-demand preparation retries before opening a session.
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            System.getLogger(ExecutionLinks.class.getName()).log(System.Logger.Level.WARNING,
                    "Saved agent runtime preload deferred ({0})", unavailable.getClass().getSimpleName());
        }
    }

    Prepared register(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            JsonNode saved,
            Preparation purpose,
            JsonNode registration,
            PythonAnalysis.Turn python,
            boolean nativeToolsEnabled)
            throws Exception {
        var prepared = register(resourcePrincipal, principal, saved, purpose, registration, python, nativeToolsEnabled, null);
        if (resourcePrincipal.equals(principal) && (purpose == Preparation.RELEASE || purpose == Preparation.DEBUG))
            experiences.remember(principal, saved, prepared);
        return prepared;
    }

    private Prepared register(WorkspacePrincipal resourcePrincipal, WorkspacePrincipal principal,
            JsonNode saved, Preparation purpose, JsonNode registration, PythonAnalysis.Turn python,
            boolean nativeToolsEnabled, BuilderModel preparedModel) throws Exception {
        String agentId = saved.path("id").asText();
        long revision = saved.path("revision").asLong();
        var selected = routing.select(saved.path("definition"));
        boolean builder = purpose == Preparation.BUILDER;
        // Builder dispatch and event reads are pinned to the primary gateway as well.
        if (builder && (selected != official || !selected.scopedGatewayConfigured()))
            throw Jdbc.fail(503, "BUILDER_RUNTIME_UNAVAILABLE");
        var builtin = builder ? BuiltinAgent.resolve(agentId) : null;
        if (builtin != null) builtin.validate(saved);
        boolean assistant = builtin != null && builtin.inlineFiles();
        if (assistant != (preparedModel != null))
            throw Jdbc.fail(409, "BUILDER_DEFINITION_MISMATCH");
        boolean nativeDebug = selected != official && nativeToolsEnabled
                && (purpose == Preparation.DEBUG || purpose == Preparation.DEFERRED_DEBUG);
        var runtime = builder
                ? ApplicationRuntime.AGENTSCOPE
                : ApplicationRuntime.from(saved.path("definition"), selected.mode());
        String epoch = runtime.checkCatalog(selected, python != null);
        var scope = selected.scope(principal);
        boolean entryRoles = RuntimePolicy.usesEntryModelRoles(saved.path("definition"), selected.mode());
        boolean roles = !builder && (entryRoles || RuntimePolicy.gatewayRoles(saved.path("definition")));
        if (registration != null && (roles && (!entryRoles || registration.hasNonNull("engine")) || runtime != ApplicationRuntime.AGENTSCOPE)
                && !runtime.engine.equals(registration.path("engine").asText()))
            throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        String loadKey = !builder && epoch != null && selected == official
                && ConfigurationStore.knowledgeBindings(saved.path("definition")).isEmpty()
                ? ConfigurationStore.hash(ConfigurationStore.JSON.writeValueAsString(List.of(
                        epoch, scope, runtime.engine, agentId, revision, saved.path("contentSha256"),
                        principal.tenantId(), principal.workspaceId(), principal.userId(),
                        resourcePrincipal.tenantId(), resourcePrincipal.workspaceId(), resourcePrincipal.userId())))
                : null;
        if (loadKey != null) {
            var loaded = loadedRoles.get(loadKey);
            if (loaded != null) return new Prepared(loaded.receipt().deepCopy(), epoch, loaded.reference());
        }
        ObjectNode definition = compiler.compile(
                resourcePrincipal, saved, selected.mode(), builtin, preparedModel).deepCopy();
        if (builtin != null && !builtin.matchesCompiled(definition))
            throw Jdbc.fail(409, "BUILDER_DEFINITION_MISMATCH");
        routing.checkCompiled(selected, definition);
        if (nativeDebug) NativeToolTurns.configure(definition);
        else if (selected != official && definition.path("definitionFiles")
                .has(io.agentstudio.platform.resources.SkillScripts.FILE))
            throw Jdbc.fail(422, "MANAGED_SCRIPT_DEBUG_ONLY");
        String agentKey = (builder ? "studio-builder-" : entryRoles ? "studio-gateway-" : "studio-")
                + registrationDigest(principal, saved, assistant);
        String stableId = UUID.nameUUIDFromBytes(
                agentKey.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        // Only a release read from our own store can supply a pin. The managed control plane
        // verifies it against the live binding and definition row as it creates the session.
        if (registration != null && selected != official && !nativeDebug && !builder
                && !definition.has("_studioMemorySnapshot") && registration.hasNonNull("officialNamespace")
                && registration.hasNonNull("officialTenant") && registration.hasNonNull("engine")
                && registration.hasNonNull("officialModelId")) {
            String version = registration.path("officialDefinitionVersion").asText();
            if (!"registered".equals(registration.path("loadStatus").asText())
                    || !agentId.equals(registration.path("agentId").asText())
                    || revision != registration.path("configurationRevision").asLong()
                    || !saved.path("contentSha256").equals(registration.path("contentSha256"))
                    || !stableId.equals(registration.path("officialAgentId").asText())
                    || !scope.path("officialTenant").equals(registration.path("officialTenant"))
                    || !scope.path("officialNamespace").equals(registration.path("officialNamespace"))
                    || !runtime.engine.equals(registration.path("engine").asText())
                    || !definition.path("model").asText().equals(registration.path("officialModelId").asText())
                    || !version.matches("[1-9][0-9]{0,8}"))
                throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
            return new Prepared(ConfigurationStore.JSON.createObjectNode().put("officialAgentId", stableId)
                    .put("engine", runtime.engine).put("agentKey", agentKey)
                    .put("definitionVersion", Integer.parseInt(version)), null);
        }
        String debugPin = selected != official && purpose == Preparation.DEFERRED_DEBUG
                && !definition.has("_studioMemorySnapshot")
                ? agentKey + "/" + ConfigurationStore.hash(definition.toString()) : null;
        // Only reuse a builder receipt after checking current model access, owner and exact compiled content.
        String gatewayKey = epoch != null && (!builder || assistant) && !definition.has("_studioMemorySnapshot")
                ? ConfigurationStore.hash(ConfigurationStore.JSON.writeValueAsString(
                        List.of(epoch, runtime.engine, agentKey, scope, definition)))
                : null;
        synchronized (PREPARATION_LOCKS.forKey(agentKey)) {
            GatewayPin cached = gatewayKey == null ? null : frozen.get(gatewayKey);
            if (cached != null)
                return new Prepared(registrationReceipt(cached, agentId, revision, saved, scope, definition, runtime),
                        epoch, cached.reference());
            Integer versionHint = debugPin == null ? null : debugVersions.get(debugPin);
            if (versionHint != null) return new Prepared(ConfigurationStore.JSON.createObjectNode()
                    .put("officialAgentId", stableId).put("engine", runtime.engine)
                    .put("agentKey", agentKey).put("definitionVersion", versionHint).put("debugPin", debugPin), null);
            // Only legacy managed registrations can predate deterministic IDs. An isolated
            // gateway resolves existing session bindings from its journal on resume.
            if (!builder && !nativeDebug && !entryRoles && selected == official && !selected.scoped()) {
                stableId = existingOfficialAgentId(principal, agentId, revision, stableId);
            }
            if (definition.has("_studioMemorySnapshot")) {
                if (memoryProjection == null)
                    throw new ConfigurationStore.Failure(422, "MEMORY_RUNTIME_NOT_ENABLED");
                var preparedMemory =
                        memoryProjection.prepare(
                                principal, stableId, definition.path("_studioMemorySnapshot"));
                definition.set("defaultMemoryStoreIds", preparedMemory.path("storeIds"));
                var files = (ObjectNode) definition.path("definitionFiles");
                files.put(
                        OfficialMemoryProjection.FILE,
                        ConfigurationStore.JSON.writeValueAsString(
                                preparedMemory.path("fixedManifest")));
                definition.remove("_studioMemorySnapshot");
            }
            JsonNode registered = fetchOrCreateAgent(selected, principal, stableId, scope, agentKey, definition, runtime, epoch, builtin);
            var agent = registered.path("agent");
            if (selected.scoped()) runtime.verifyReceipt(agent);
            if (!agent.path("tenant").equals(scope.path("officialTenant"))
                    || !agent.path("namespace").equals(scope.path("officialNamespace")))
                throw new ConfigurationStore.Failure(502, "OFFICIAL_SCOPE_MISMATCH");
            if (!agent.path("agentKey").asText().equals(agentKey)
                    || !agent.path("status").asText().equals("active"))
                throw new ConfigurationStore.Failure(409, "OFFICIAL_AGENT_NOT_READY");
            String officialAgent = agent.path("id").asText();
            if (officialAgent.isBlank())
                throw new ConfigurationStore.Failure(502, "OFFICIAL_AGENT_ID_MISSING");
            var actual = verifyDefinition(selected, principal, registered, officialAgent, definition, builtin);
            if (debugPin != null && stableId.equals(officialAgent) && actual.path("version").canConvertToInt()) {
                int version = actual.get("version").intValue();
                debugVersions.put(debugPin, version);
                return new Prepared(ConfigurationStore.JSON.createObjectNode()
                        .put("officialAgentId", stableId).put("engine", runtime.engine)
                        .put("agentKey", agentKey).put("definitionVersion", version).put("debugPin", debugPin), null);
            }
            var pin = new GatewayPin(officialAgent, actual.path("version").asText(),
                    selected.scoped() ? registered.path("registrationRef").textValue() : null);
            var receipt = registrationReceipt(pin, agentId, revision, saved, scope, definition, runtime);
            if (gatewayKey != null && stableId.equals(officialAgent)) {
                frozen.put(gatewayKey, pin);
                // Knowledge and script grants are revocable outside a configuration revision.
                if (loadKey != null && !definition.path("definitionFiles").has(io.agentstudio.platform.resources.SkillScripts.FILE))
                    loadedRoles.put(loadKey, new Prepared(receipt.deepCopy(), epoch, pin.reference()));
            }
            return new Prepared(receipt, epoch, pin.reference());
        }
    }

    static String registrationDigest(WorkspacePrincipal principal, JsonNode saved, boolean assistant) throws Exception {
        return ConfigurationStore.hash(String.join("/", principal.tenantId(), principal.workspaceId(),
                principal.userId(), saved.get("id").asText(), Long.toString(saved.get("revision").asLong()),
                saved.get("contentSha256").asText()) + (assistant ? "/inline-files-v1" : ""));
    }

    private String existingOfficialAgentId(
            WorkspacePrincipal principal, String agentId, long revision, String fallback)
            throws SQLException {
        try (var c = db.connection();
                var st =
                        c.prepareStatement(
                                "SELECT official_agent_id FROM studio_agent_session_view WHERE"
                                        + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                        + " agent_id=? AND configuration_revision=? AND"
                                        + " official_agent_id IS NOT NULL")) {
            bind(st, principal);
            st.setString(4, agentId);
            st.setLong(5, revision);
            try (var rs = st.executeQuery()) {
                if (rs.next()) return rs.getString(1);
            }
        }
        return fallback;
    }

    private JsonNode fetchOrCreateAgent(
            OfficialServiceClient selected,
            WorkspacePrincipal principal,
            String stableId,
            JsonNode scope,
            String agentKey,
            ObjectNode definition,
            ApplicationRuntime runtime,
            String epoch, BuiltinAgent builtin)
            throws Exception {
        JsonNode registered = null;
        String agentPath = "/api/v1/agents/" + stableId;
        if (selected != official) {
            try {
                var combined = selected.request(principal, "GET", agentPath + "/definition?includeAgent=true", null);
                if (combined.path("agent").isObject() && combined.path("definition").isObject()
                        && stableId.equals(combined.at("/agent/id").asText())) registered = combined;
            } catch (ConfigurationStore.Failure absent) {
                if (!absent.getMessage().equals("OFFICIAL_SERVICE_HTTP_404")) throw absent;
            }
        }
        try {
            if (registered == null) registered = selected.request(principal, "GET", agentPath, null);
        } catch (ConfigurationStore.Failure absent) {
            if (!absent.getMessage().equals("OFFICIAL_SERVICE_HTTP_404")) throw absent;
        }
        if (registered == null) {
            ObjectNode create =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("id", stableId)
                            .put("tenant", scope.path("officialTenant").asText())
                            .put("namespace", scope.path("officialNamespace").asText())
                            .put("agentKey", agentKey)
                            .put("displayName", definition.path("name").asText())
                            .put("ownerType", "user");
            create.set(
                    "binding",
                    ConfigurationStore.JSON.valueToTree(Map.of("kind", "managed", "priority", 100)));
            if (selected.scoped() && builtin == null) compiler.prepareGatewayModels(principal, definition);
            create.set("definition", definition);
            registered = selected.request(principal, "POST", "/api/v1/agents", create, runtime, epoch, builtin);
            runtime.verifyReceipt(registered.path("agent"));
        }
        return registered;
    }

    private JsonNode verifyDefinition(
            OfficialServiceClient selected,
            WorkspacePrincipal principal,
            JsonNode registered,
            String officialAgent,
            ObjectNode definition,
            BuiltinAgent builtin)
            throws Exception {
        var actual = registered.path("definition");
        if (!actual.isObject())
            actual =
                    selected.request(
                                    principal,
                                    "GET",
                                    "/api/v1/agents/" + officialAgent + "/definition",
                                    null)
                            .path("definition");
        if (selected.scoped()) {
            // Check the published tool catalogue without requiring a credential echo.
            for (var server : definition.path("mcpServers")) {
                if (server instanceof ObjectNode object) object.remove("headers");
            }
        }
        for (String field :
                List.of("model", "system", "maxIters", "skills", "tools", "mcpServers", "customTools")) {
            if (!definition.path(field).equals(actual.path(field)))
                throw new ConfigurationStore.Failure(502, "OFFICIAL_DEFINITION_MISMATCH");
        }
        if (builtin != null) builtin.verifyRegistration(definition, actual);
        if (definition.has("defaultMemoryStoreIds")
                && !definition
                        .path("defaultMemoryStoreIds")
                        .equals(actual.path("defaultMemoryStoreIds")))
            throw new ConfigurationStore.Failure(502, "OFFICIAL_MEMORY_BINDING_MISMATCH");
        if (actual.path("version").asLong() < 1)
            throw new ConfigurationStore.Failure(502, "OFFICIAL_DEFINITION_VERSION_MISSING");
        return actual;
    }

    static ObjectNode registrationReceipt(
            GatewayPin pin,
            String agentId,
            long revision,
            JsonNode saved,
            JsonNode scope,
            JsonNode definition,
            ApplicationRuntime runtime) {
        return ConfigurationStore.JSON.createObjectNode()
                .put("officialAgentId", pin.id())
                .put("officialDefinitionVersion", pin.version())
                .put("agentId", agentId)
                .put("configurationRevision", Long.toString(revision))
                .put("contentSha256", saved.path("contentSha256").asText())
                .put("officialTenant", scope.path("officialTenant").asText())
                .put("officialNamespace", scope.path("officialNamespace").asText())
                .put("officialModelId", definition.path("model").asText())
                .put("engine", runtime.engine)
                .put("loadStatus", "registered");
    }

    private static void bind(PreparedStatement statement, WorkspacePrincipal principal)
            throws SQLException {
        statement.setString(1, principal.tenantId());
        statement.setString(2, principal.workspaceId());
        statement.setString(3, principal.userId());
    }
}
