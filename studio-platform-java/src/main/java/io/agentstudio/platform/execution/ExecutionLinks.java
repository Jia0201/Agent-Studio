package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.PythonAnalysis;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.RelationalValues;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.*;
import java.time.Instant;
import java.util.*;

import javax.sql.DataSource;

/** Correlation and delivery receipts only; official Service owns running/terminal state. */
public final class ExecutionLinks {
    /** Existing sessions keep their original engine ID across the 2.0.5 maintenance upgrade. */
    public static boolean isAgentScopeEngine(String engine) {
        return ApplicationRuntime.AGENTSCOPE.engine.equals(engine)
                || "agentscope-service-java-2.0.4".equals(engine);
    }

    public static boolean matchesEngine(JsonNode definition, String engine) {
        var expected = ApplicationRuntime.from(definition);
        if (expected == ApplicationRuntime.PI && ApplicationRuntime.PI_NATIVE.engine.equals(engine)) return true;
        return expected == ApplicationRuntime.AGENTSCOPE
                ? isAgentScopeEngine(engine)
                : expected.engine.equals(engine);
    }

    public boolean matchesCurrentEngine(JsonNode definition, String engine) {
        return ApplicationRuntime.from(definition, official.mode()).engine.equals(engine);
    }

    private final Map<String, Integer> debugVersions = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Integer> entry) {
                    return size() > 512;
                }
            });
    // Only IDs/version numbers survive a request. A restarted gateway has a different
    // epoch, so it must register again even while this process stays up.
    private record GatewayPin(String id, String version) {}
    // The gateway generation belongs to this handshake, never to a persisted release.
    private record Prepared(JsonNode receipt, String epoch) {}
    private enum Preparation { RELEASE, BUILDER, SESSION, DEBUG, DEFERRED_DEBUG }
    private final RuntimePreparationState.Cache<GatewayPin> frozen = new RuntimePreparationState.Cache<>(512);
    private final Jdbc db;
    private final ConfigurationStore configurations;
    private final DefinitionCompiler compiler;
    private final OfficialServiceClient official;
    private final ExecutionRouting routing;
    final KnowledgeTurns knowledge;
    private OfficialMemoryProjection memoryProjection;
    private OfficialRunExport observations;
    DebugRunAssociations debugRuns;
    volatile DebugSessionHistory sessionHistory;
    private WorkbenchDispatch workbench;

    public void workbenchDispatch(WorkbenchDispatch dispatcher) {
        this.workbench = Objects.requireNonNull(dispatcher);
    }

    public boolean deferred(String preference) {
        return workbench != null && scopedSessions() && WorkbenchDispatch.PREFERENCE.equalsIgnoreCase(preference);
    }

    public JsonNode submissionStatus(WorkspacePrincipal owner, String id, String key, String deployment) throws Exception {
        if (workbench == null) throw Jdbc.fail(404, "SESSION_NOT_FOUND");
        return workbench.status(owner, id, key, deployment);
    }


    public void debugRuns(DebugRunAssociations index) {
        this.debugRuns = Objects.requireNonNull(index);
    }
    private static final RuntimePreparationState.Locks PREPARATION_LOCKS =
            new RuntimePreparationState.Locks(128);

    public ExecutionLinks(
            DataSource db,
            ConfigurationStore configurations,
            DefinitionCompiler compiler,
            OfficialServiceClient official) {
        this.db = new Jdbc(db, configurations.schema());
        this.configurations = configurations;
        this.knowledge = new KnowledgeTurns(this.db, configurations);
        this.compiler = compiler;
        this.official = official;
        this.routing = new ExecutionRouting(official);
    }

    public ExecutionLinks nativeAgentScope(OfficialServiceClient client) {
        routing.configure(client);
        return this;
    }

    private SessionFiles sessionFiles;
    private PythonAnalysis analysis;
    private NativeToolTurns nativeTools;

    public void enableNativeTools(io.agentstudio.platform.resources.InternalSkillAccess skills) {
        routing.enableNativeTools(skills != null);
        sessionFiles.enableManaged();
        nativeTools = new NativeToolTurns(db, this, sessionFiles, skills);
    }

    JsonNode nativeToolCall(JsonNode body) throws Exception {
        if (nativeTools == null) throw Jdbc.fail(403, "MANAGED_GRANT_FORBIDDEN");
        return nativeTools.handle(body);
    }

    JsonNode nativeEvents(WorkspacePrincipal owner, String id) throws Exception {
        var link = session(owner, id);
        var selected = routing.forSession(link);
        if (selected == official) throw Jdbc.fail(403, "MANAGED_SESSION_FORBIDDEN");
        officialId(link);
        return selected.runtimeRequest(owner, "GET", "/api/sessions/"
                + link.get("officialRuntimeSessionId").asText() + "/events?after=0", null);
    }

    ArrayNode decorateNative(WorkspacePrincipal owner, JsonNode link, ArrayNode runs) throws Exception {
        for (var item : runs) {
            var run = (ObjectNode) item;
            run.put("agentId", link.path("agentId").asText());
            String runId = run.path("id").asText();
            if (LegacyExecutionProjection.uuid(runId))
                run.put("traceId", OfficialRunExport.traceId(owner, link.path("id").asText(), runId));
        }
        if (nativeTools != null && "managed".equals(link.path("runner").asText()))
            nativeTools.decorate(owner, link.get("id").asText(), runs);
        return runs;
    }

    public void pythonAnalysis(PythonAnalysis analysis) {
        this.analysis = Objects.requireNonNull(analysis);
    }

    public boolean pythonEnabled(WorkspacePrincipal owner, JsonNode saved) throws Exception {
        if (!scopedSessions() || analysis == null) return false;
        if (ExecutionRouting.needsManaged(saved.path("definition"), official.mode()))
            return nativeTools != null && analysis.enabled(owner, saved, true);
        if (!analysis.enabled(owner, saved)) return false;
        var catalog = official.request("GET", "/api/v1/runtimes", null);
        return ApplicationRuntime.from(saved.path("definition"), official.mode()).available(catalog, official.mode())
                && catalog.path("pythonAnalysis").booleanValue();
    }

    public PythonAnalysis.Turn pythonTurn(WorkspacePrincipal owner, JsonNode saved, JsonNode mode)
            throws Exception {
        if (mode == null) return null;
        boolean managed = ExecutionRouting.needsManaged(saved.path("definition"), official.mode());
        if (!scopedSessions() || analysis == null || managed && nativeTools == null)
            throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
        // permit checks the actor and policy. Check the gateway capability together with
        // engine availability in the delivery worker, not in another blocking HTTP call.
        return analysis.permit(owner, saved, mode, managed);
    }

    public void sessionFiles(SessionFiles files) {
        sessionFiles = Objects.requireNonNull(files);
    }

    public SessionFiles sessionFiles() { return sessionFiles; }

    /** Null preserves the text-only protocol. An empty array authorizes output-only tools. */
    public ArrayNode files(JsonNode body) throws Exception {
        if (!body.has("attachments") && !body.has("fileAccess")) return null;
        if (body.has("fileAccess") && (!body.path("fileAccess").isBoolean()
                || !body.path("fileAccess").booleanValue()))
            throw Jdbc.fail(400, "INVALID_FILE_ACCESS");
        if (!scopedSessions() || sessionFiles == null) throw Jdbc.fail(409, "SESSION_FILES_DISABLED");
        return body.has("attachments") ? SessionFiles.validate(body.get("attachments"))
                : ConfigurationStore.JSON.createArrayNode();
    }

    public BuilderRuntime builderRuntime(Resources resources) {
        return new BuilderRuntime(resources, this, official);
    }

    public boolean isolatedSessions() {
        return official != null && official.isolated();
    }

    public boolean scopedSessions() {
        return official != null && official.scoped();
    }

    public ExecutionLinks memoryProjection(OfficialMemoryProjection projection) {
        this.memoryProjection = projection;
        return this;
    }

    public void observations(OfficialRunExport exporter) {
        this.observations = Objects.requireNonNull(exporter);
    }

    public JsonNode resources(WorkspacePrincipal principal, String agentId) throws Exception {
        if (agentId != null) configurations.get(principal, agentId, null);
        return compiler.catalog(principal, agentId);
    }

    public void validate(WorkspacePrincipal principal, JsonNode saved) throws Exception {
        var selected = routing.select(saved.path("definition"));
        ApplicationRuntime.from(saved.path("definition"), selected.mode()).requireAvailable(selected);
        routing.checkCompiled(selected, compiler.compile(principal, saved));
    }

    public void checkAttachments(JsonNode saved, ArrayNode files) {
        if (nativeTools == null && files != null && !files.isEmpty() && ExecutionRouting.needsManaged(saved.path("definition"), official.mode()))
            throw Jdbc.fail(422, "AGENTSCOPE_NATIVE_FILES_UNSUPPORTED");
    }

    /** Native file grants belong only to the personal debug path, even when native tools are enabled. */
    public SessionFiles publishedSessionFiles(JsonNode fixed) {
        return scopedSessions() && sessionFiles != null
                        && !ExecutionRouting.needsManaged(fixed.path("definition"), official.mode())
                ? sessionFiles : null;
    }

    public void checkPublishedAttachments(JsonNode fixed, ArrayNode files) {
        if (files == null || files.isEmpty()) return;
        if (!scopedSessions() || sessionFiles == null) throw Jdbc.fail(409, "SESSION_FILES_DISABLED");
        if (publishedSessionFiles(fixed) == null) throw Jdbc.fail(422, "AGENTSCOPE_NATIVE_FILES_UNSUPPORTED");
    }

    public JsonNode runtimeEvents(WorkspacePrincipal principal, String id, String after)
            throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        return runtimePage(principal, session(principal, id), after, false, true).events();
    }

    // The caller has already loaded this visible link for this principal in the same request.
    JsonNode projectionEvents(WorkspacePrincipal principal, JsonNode link) throws Exception {
        return runtimePage(principal, link, "0", false, true).events();
    }

    // Paging through retained sessions must not queue a second observability export.
    JsonNode historyEvents(WorkspacePrincipal principal, String id) throws Exception {
        return runtimePage(principal, session(principal, id), "0", false, false).events();
    }

    record RuntimePage(JsonNode events, JsonNode preview, boolean replyAllowed) {}

    // Use the same owner-scoped history read. Older data planes ignore the query parameter
    // and return the original array. Ephemeral text never enters the evidence pipeline.
    RuntimePage projectionPage(WorkspacePrincipal principal, JsonNode link, boolean workbench) throws Exception {
        return projectionPage(principal, link, workbench, debugSession(principal, link.get("id").asText()));
    }

    RuntimePage projectionPage(WorkspacePrincipal principal, SessionSnapshot snapshot, boolean workbench) throws Exception {
        return projectionPage(principal, snapshot.link(), workbench, snapshot.debug());
    }

    private RuntimePage projectionPage(WorkspacePrincipal principal, JsonNode link,
            boolean workbench, boolean debug) throws Exception {
        boolean nativeRoute = "managed".equals(link.path("runner").textValue())
                && isAgentScopeEngine(link.path("engine").textValue());
        String sessionId = link.get("id").asText();
        boolean replyAllowed = (nativeRoute || routing.forSession(link).scoped())
                && (debug || workbench && plazaSession(principal, sessionId));
        return runtimePage(principal, link, "0", replyAllowed, true);
    }

    /** The caller already verified the actor and a live marker. Check the publication again,
     * then ask for only the overlapping tail event and a fresh, non-persistent reply. */
    RuntimePage liveTail(WorkspacePrincipal owner, SessionSnapshot snapshot, long cursor) throws Exception {
        var link = snapshot.link();
        boolean managed = "managed".equals(link.path("runner").textValue())
                && isAgentScopeEngine(link.path("engine").textValue());
        if (cursor < 2 || !(managed || routing.forSession(link).scoped())
                || !(snapshot.debug() || plazaSession(owner, link.get("id").asText()))) return null;
        return runtimePage(owner, link, Long.toString(cursor - 1), true, false);
    }

    private RuntimePage runtimePage(WorkspacePrincipal principal, JsonNode link, String after,
            boolean replyAllowed, boolean observe) throws Exception {
        var selected = routing.forSession(link);
        officialId(link);
        String runtimeId = link.path("officialRuntimeSessionId").asText();
        var page = selected.runtimeHistory(principal, runtimeId, after, replyAllowed);
        boolean envelope = replyAllowed && !selected.scoped() && page.isObject();
        var raw = envelope ? page.path("events") : page;
        if (!raw.isArray()) throw Jdbc.fail(502, "OFFICIAL_EVIDENCE_UNAVAILABLE");
        for (var event : raw)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, link.get("id").asText(), raw);
        if (observe && sessionHistory != null && "0".equals(after)) sessionHistory.observe(principal, link, raw);
        if (observe && observations != null && "0".equals(after)) observeRuntime(principal, link, selected, raw);
        return new RuntimePage(raw, envelope ? page.get("replyPreview") : null, replyAllowed);
    }

    private void observeRuntime(WorkspacePrincipal principal, JsonNode link,
            OfficialServiceClient selected, JsonNode raw) {
        if (selected.mode().scoped())
            observations.observeGateway(principal, link, raw,
                    after -> selected.controlHistory(principal, link.path("officialSessionId").asText(), after));
        else observations.observe(principal, link, raw);
    }

    /**
     * Register and verify the fixed official definition; this never creates a chat or calls a
     * model.
     */
    public JsonNode prepareConfiguration(WorkspacePrincipal principal, JsonNode supplied)
            throws Exception {
        return prepareConfigurationFor(principal, principal, supplied);
    }

    /** Internal grant boundary: callers must validate the immutable publication grant first. */
    public JsonNode prepareGrantedConfiguration(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal runtimePrincipal,
            JsonNode supplied)
            throws Exception {
        requireGrantedScope(resourcePrincipal, runtimePrincipal);
        return prepareConfigurationFor(resourcePrincipal, runtimePrincipal, supplied);
    }

    private JsonNode prepareConfigurationFor(
            WorkspacePrincipal resourcePrincipal, WorkspacePrincipal principal, JsonNode supplied)
            throws Exception {
        var saved =
                configurations.get(
                        resourcePrincipal,
                        supplied.path("id").asText(),
                        Long.valueOf(supplied.path("revision").asText()));
        if (!saved.path("contentSha256").equals(supplied.path("contentSha256")))
            throw new ConfigurationStore.Failure(409, "CONFIGURATION_VERSION_MISMATCH");
        return register(resourcePrincipal, principal, saved, Preparation.RELEASE, null, null).receipt();
    }

    /** Internal, server-constructed definition. Never resolve it through user application links. */
    JsonNode registerBuilder(WorkspacePrincipal principal, JsonNode saved) throws Exception {
        if (!BuilderRuntime.knownDefinition(saved))
            throw new ConfigurationStore.Failure(409, "BUILDER_DEFINITION_MISMATCH");
        return register(principal, principal, saved, Preparation.BUILDER, null, null).receipt();
    }

    private Prepared register(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            JsonNode saved,
            Preparation purpose, JsonNode registration, PythonAnalysis.Turn python)
            throws Exception {
        String agentId = saved.path("id").asText();
        long revision = saved.path("revision").asLong();
        var selected = routing.select(saved.path("definition"));
        boolean builder = purpose == Preparation.BUILDER;
        boolean nativeDebug = selected != official && nativeTools != null
                && (purpose == Preparation.DEBUG || purpose == Preparation.DEFERRED_DEBUG);
        var runtime = builder
                ? ApplicationRuntime.AGENTSCOPE
                : ApplicationRuntime.from(saved.path("definition"), selected.mode());
        String epoch = runtime.checkCatalog(selected, python != null);
        var scope = selected.scope(principal);
        ObjectNode definition = compiler.compile(resourcePrincipal, saved).deepCopy();
        routing.checkCompiled(selected, definition);
        if (nativeDebug) NativeToolTurns.configure(definition);
        else if (selected != official && definition.path("definitionFiles")
                .has(io.agentstudio.platform.resources.SkillScripts.FILE))
            throw Jdbc.fail(422, "MANAGED_SCRIPT_DEBUG_ONLY");
        if (builder) {
            // This internal one-shot chat has no memory resources. Only the Builder store
            // persists its draft. Do not ask the model to extract another copy after the turn.
            ((ObjectNode) definition.path("definitionFiles")).put(BuilderRuntime.NO_MEMORY_FILE, "1");
        }
        String agentKey =
                (builder ? "studio-builder-" : nativeDebug ? "studio-tools-v1-" : "studio-")
                        + ConfigurationStore.hash(
                                principal.tenantId()
                                        + "/"
                                        + principal.workspaceId()
                                        + "/"
                                        + principal.userId()
                                        + "/"
                                        + agentId
                                        + "/"
                                        + revision
                                        + "/"
                                        + saved.path("contentSha256").asText());
        String stableId = UUID.nameUUIDFromBytes(
                agentKey.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        if (registration != null && runtime != ApplicationRuntime.AGENTSCOPE
                && !runtime.engine.equals(registration.path("engine").asText()))
            throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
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
        String gatewayKey = epoch != null && !builder && !definition.has("_studioMemorySnapshot")
                ? ConfigurationStore.hash(ConfigurationStore.JSON.writeValueAsString(List.of(epoch, runtime.engine, agentKey, scope, definition))) : null;
        synchronized (PREPARATION_LOCKS.forKey(agentKey)) {
            GatewayPin cached = gatewayKey == null ? null : frozen.get(gatewayKey);
            if (cached != null)
                return new Prepared(registrationReceipt(cached, agentId, revision, saved, scope, definition, runtime), epoch);
            Integer versionHint = debugPin == null ? null : debugVersions.get(debugPin);
            if (versionHint != null) return new Prepared(ConfigurationStore.JSON.createObjectNode()
                    .put("officialAgentId", stableId).put("engine", runtime.engine)
                    .put("agentKey", agentKey).put("definitionVersion", versionHint).put("debugPin", debugPin), null);
            // Existing sessions retain their original official IDs from before deterministic
            // registration.
            if (!builder && !nativeDebug && selected == official) {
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
                        if (rs.next()) stableId = rs.getString(1);
                    }
                }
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
            JsonNode registered = null;
            String agentPath = "/api/v1/agents/" + stableId;
            // The managed definition endpoint already reads the catalog row. Its opt-in
            // response is gated by both inspect and discover. A missing definition alone
            // must never trigger a second registration of an existing agent.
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
                        ConfigurationStore.JSON.valueToTree(
                                Map.of("kind", "managed", "priority", 100)));
                create.set("definition", definition);
                registered = selected.request(principal, "POST", "/api/v1/agents", create, runtime, epoch);
                // Only a new registration reports the override. A subsequent GET can reflect
                // the gateway's current default, which is not the pin of this revision.
                runtime.verifyReceipt(registered.path("agent"));
            }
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
                    List.of("model", "system", "maxIters", "skills", "tools", "mcpServers")) {
                if (!definition.path(field).equals(actual.path(field)))
                    throw new ConfigurationStore.Failure(502, "OFFICIAL_DEFINITION_MISMATCH");
            }
            // The catalog returns a pinned workspace binding, not its raw definition files.
            if (builder && (actual.path("workspaceId").asText("").isBlank()
                    || actual.at("/workspaceBinding/version").asInt() < 1
                    || actual.at("/workspaceBinding/digest").asText("").isBlank()))
                throw new ConfigurationStore.Failure(502, "BUILDER_DEFINITION_MISMATCH");
            if (definition.has("defaultMemoryStoreIds")
                    && !definition
                            .path("defaultMemoryStoreIds")
                            .equals(actual.path("defaultMemoryStoreIds")))
                throw new ConfigurationStore.Failure(502, "OFFICIAL_MEMORY_BINDING_MISMATCH");
            if (actual.path("version").asLong() < 1)
                throw new ConfigurationStore.Failure(502, "OFFICIAL_DEFINITION_VERSION_MISSING");
            if (debugPin != null && stableId.equals(officialAgent) && actual.path("version").canConvertToInt()) {
                int version = actual.get("version").intValue();
                debugVersions.put(debugPin, version);
                return new Prepared(ConfigurationStore.JSON.createObjectNode()
                        .put("officialAgentId", stableId).put("engine", runtime.engine)
                        .put("agentKey", agentKey).put("definitionVersion", version).put("debugPin", debugPin), null);
            }
            var pin = new GatewayPin(officialAgent, actual.path("version").asText());
            if (gatewayKey != null && stableId.equals(officialAgent)) frozen.put(gatewayKey, pin);
            return new Prepared(registrationReceipt(pin, agentId, revision, saved, scope, definition, runtime), epoch);
        }
    }

    private static ObjectNode registrationReceipt(GatewayPin pin, String agentId, long revision,
            JsonNode saved, JsonNode scope, JsonNode definition, ApplicationRuntime runtime) {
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

    public JsonNode createSession(
            WorkspacePrincipal principal, String agentId, long revision, String key)
            throws Exception {
        return createSessionFor(principal, principal, agentId, revision, key, null, false, null);
    }

    public JsonNode createPlazaSession(WorkspacePrincipal principal, String agentId, long revision,
            String key, String releaseId) throws Exception {
        return createSessionFor(principal, principal, agentId, revision, key, null, false,
                RequestFields.uuid(releaseId));
    }

    public boolean plazaSession(WorkspacePrincipal principal, String sessionId) throws Exception {
        return db.read(c -> DebugSessionHistory.activePlaza(c, principal, sessionId));
    }

    public String plazaRelease(WorkspacePrincipal principal, String sessionId) throws Exception {
        return db.read(c -> DebugSessionHistory.plazaRelease(c, principal, sessionId));
    }

    /** Record the origin only at creation. No existing session can acquire this permission. */
    public JsonNode createDebugSession(WorkspacePrincipal principal, String agentId, long revision,
            String key, PythonAnalysis.Turn python) throws Exception {
        return createSessionFor(principal, principal, agentId, revision, key, python, true, null);
    }

    public boolean debugSession(WorkspacePrincipal principal, String sessionId) throws Exception {
        return db.read(c -> DebugSessionHistory.isDebug(c, principal, sessionId));
    }

    public boolean pythonSession(WorkspacePrincipal principal, String sessionId, String agentId,
            long revision) throws Exception {
        if (!scopedSessions()) return false;
        try {
            var snapshot = sessionSnapshot(principal, sessionId);
            var link = snapshot.link();
            return "origin:python_debug".equals(snapshot.origin())
                    && link.hasNonNull("officialSessionId")
                    && agentId.equals(link.get("agentId").asText())
                    && revision == link.get("configurationRevision").asLong();
        } catch (ConfigurationStore.Failure e) {
            if (e.status == 404) return false;
            throw e;
        }
    }

    /** No HTTP route exposes this method. The consumer never acquires resource write access. */
    public JsonNode createGrantedSession(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal runtimePrincipal,
            String agentId,
            long revision,
            String key)
            throws Exception {
        requireGrantedScope(resourcePrincipal, runtimePrincipal);
        return createSessionFor(resourcePrincipal, runtimePrincipal, agentId, revision, key, null, false, null);
    }

    private JsonNode createSessionFor(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            String agentId,
            long revision,
            String key,
            PythonAnalysis.Turn python, boolean debug, String plazaRelease)
            throws Exception {
        requireKey(key);
        var saved = configurations.get(resourcePrincipal, agentId, revision);
        return openSession(resourcePrincipal, principal, saved, key, python, debug, plazaRelease, null).link();
    }

    private SessionSnapshot openSession(WorkspacePrincipal resourcePrincipal, WorkspacePrincipal principal,
            JsonNode saved, String key, PythonAnalysis.Turn python, boolean debug, String plazaRelease,
            JsonNode registration) throws Exception {
        requireKey(key);
        String agentId = saved.get("id").asText();
        long revision = saved.get("revision").asLong();
        var selected = routing.select(saved.path("definition"));
        boolean managed = selected != official;
        if (managed && python != null && (nativeTools == null || !debug)) throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
        String sessionId = sessionId(principal, key);
        try {
            var snapshot = sessionSnapshot(principal, sessionId, true);
            var existing = snapshot.link();
            requireSameOrigin(snapshot, debug, plazaRelease);
            if (!existing.path("agentId").asText().equals(agentId)
                    || existing.path("configurationRevision").asLong() != revision)
                throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
            officialId(existing);
            if (selected != routing.forSession(existing)) throw Jdbc.fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
            return snapshot;
        } catch (ConfigurationStore.Failure absent) {
            if (absent.status != 404) throw absent;
        }
        if (python != null) python.requireCurrent(principal, db);
        var runtime = ApplicationRuntime.from(saved.path("definition"), selected.mode());
        // Register/read back a fixed definition before claiming a chat creation. A failed
        // registration has not submitted a chat or turn and must not strand this key.
        // This immutable revision was read above, not supplied by the client.
        var prepared = register(resourcePrincipal, principal, saved,
                debug ? Preparation.DEBUG : Preparation.SESSION, registration, python);
        String createdAt = Instant.now().toString();
        boolean pythonDebug = debug && (python != null || managed && nativeTools != null);
        String origin = plazaRelease != null ? "origin:plaza:" + plazaRelease
                : !debug ? null : pythonDebug ? "origin:python_debug" : "origin:debug";
        var reserve = reserveSession(principal, agentId, revision, sessionId, managed, origin, createdAt, runtime.engine);
        try {
            if (debug || managed || plazaRelease != null) db.tx(reserve);
            else try (var connection = db.connection()) {
                reserve.run(connection);
            }
        } catch (SQLException e) {
            if (!Set.of("23000", "23505").contains(e.getSQLState())) throw e;
            var snapshot = sessionSnapshot(principal, sessionId, true);
            var existing = snapshot.link();
            requireSameOrigin(snapshot, debug, plazaRelease);
            if (!existing.path("agentId").asText().equals(agentId)
                    || !existing.path("configurationRevision")
                            .asText()
                            .equals(Long.toString(revision)))
                throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
            officialId(existing);
            if (selected != routing.forSession(existing)) throw Jdbc.fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
            return snapshot;
        }
        return linkSession(principal, saved, sessionId, origin, createdAt, prepared, selected, runtime);
    }

    private static String sessionId(WorkspacePrincipal principal, String key) {
        return
                UUID.nameUUIDFromBytes(
                                (principal.tenantId()
                                                + "/"
                                                + principal.workspaceId()
                                                + "/"
                                                + principal.userId()
                                                + "/"
                                                + key)
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString();
    }

    private Jdbc.Work<Void> reserveSession(WorkspacePrincipal principal, String agentId, long revision,
            String sessionId, boolean managed, String origin, String createdAt, String engine) {
        return con -> {
            Jdbc.update(
                    con,
                    "INSERT INTO studio_agent_session_view"
                        + " (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,created_at)"
                        + " VALUES (?,?,?,?,?,?,?,?)",
                    principal.tenantId(),
                    principal.workspaceId(),
                    principal.userId(),
                    sessionId,
                    agentId,
                    revision,
                    engine,
                    createdAt);
            if (managed) routing.reserve(con, principal, sessionId, agentId, revision);
            if (origin != null) {
                // ':' is reserved for server operations and cannot be supplied as a turn key.
                Jdbc.update(con, """
                        INSERT INTO studio_agent_delivery_view
                          (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                         VALUES (?,?,?,?,?,?,'acknowledged',NULL)
                        """, principal.tenantId(),principal.workspaceId(),principal.userId(),sessionId,
                        origin, ConfigurationStore.hash(("origin:python_debug".equals(origin) ? "python-debug" : origin) + "/v1/" + sessionId));
            }
            return null;
        };
    }

    private SessionSnapshot linkSession(WorkspacePrincipal principal, JsonNode saved, String sessionId,
            String origin, String createdAt, Prepared registration, OfficialServiceClient selected,
            ApplicationRuntime runtime) throws Exception {
        var prepared = registration.receipt();
        String agentId = saved.get("id").asText();
        long revision = saved.get("revision").asLong();
        var scope = selected.scope(principal);
        boolean managed = selected != official;
        String officialAgent = prepared.path("officialAgentId").asText();
        ObjectNode createSession =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("tenant", scope.path("officialTenant").asText())
                        .put("namespace", scope.path("officialNamespace").asText())
                        .put("agentId", officialAgent)
                        .put("title", saved.at("/definition/name").asText());
        boolean pinned = prepared.has("definitionVersion");
        if (selected.scoped() && registration.epoch() != null)
            createSession.put("registrationEpoch", registration.epoch());
        if (pinned) {
            createSession.set("agentKey", prepared.get("agentKey"));
            createSession.set("definitionVersion", prepared.get("definitionVersion"));
        }
        JsonNode created;
        try {
            created = selected.request(principal, "POST", pinned ? "/api/v1/chats/registered" : "/api/v1/chats",
                    createSession, runtime);
        } catch (ConfigurationStore.Failure error) {
            if (prepared.has("debugPin")) {
                debugVersions.remove(prepared.path("debugPin").asText());
                if (error.status == 409) throw Jdbc.fail(409, "OFFICIAL_DEFINITION_MISMATCH");
            }
            if (pinned && error.status == 409) throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
            throw error;
        }
        if (pinned && (!prepared.get("definitionVersion").equals(created.path("definitionVersion"))
                || !createSession.get("agentId").equals(created.at("/chat/agentId")))) {
            if (prepared.has("debugPin")) {
                debugVersions.remove(prepared.path("debugPin").asText());
                throw Jdbc.fail(409, "OFFICIAL_DEFINITION_MISMATCH");
            }
            throw Jdbc.fail(409, "PUBLICATION_CONFIGURATION_MISMATCH");
        }
        var chat = created.path("chat");
        runtime.verifyChat(chat);
        if (!runtime.matchesChat(chat, selected.mode()))
            throw new ConfigurationStore.Failure(502, "SANDBOX_RECEIPT_MISMATCH");
        for (String field : List.of("tenant", "namespace", "agentId"))
            if (chat.has(field) && !createSession.path(field).equals(chat.path(field)))
                throw new ConfigurationStore.Failure(502, "OFFICIAL_SCOPE_MISMATCH");
        String officialSession = chat.path("sessionId").asText();
        if (officialSession.isBlank()
                || chat.path("id").asText().isBlank()
                || chat.path("runtimeSessionId").asText().isBlank())
            throw new ConfigurationStore.Failure(502, "OFFICIAL_SESSION_ID_MISSING");
        try (var connection = db.connection();
                var statement =
                        connection.prepareStatement(
                                "UPDATE studio_agent_session_view SET"
                                    + " official_session_id=?,official_agent_id=?,official_chat_id=?,official_runtime_session_id=?"
                                    + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND"
                                    + " session_id=? AND official_session_id IS NULL AND agent_id=? AND configuration_revision=? AND created_at=?")) {
            statement.setString(1, officialSession);
            statement.setString(2, officialAgent);
            statement.setString(3, chat.path("id").asText());
            statement.setString(4, chat.path("runtimeSessionId").asText());
            statement.setString(5, principal.tenantId());
            statement.setString(6, principal.workspaceId());
            statement.setString(7, principal.userId());
            statement.setString(8, sessionId);
            statement.setString(9, agentId);
            statement.setLong(10, revision);
            statement.setString(11, createdAt);
            if (statement.executeUpdate() != 1)
                throw new ConfigurationStore.Failure(409, "SESSION_LINK_CONFLICT");
        }
        // The conditional write above linked this exact chat. Replays always re-read the durable row.
        var link = ConfigurationStore.JSON.createObjectNode().put("id", sessionId)
                .put("agentId", agentId).put("configurationRevision", Long.toString(revision))
                .put("officialSessionId", officialSession).put("officialAgentId", officialAgent)
                .put("officialChatId", chat.get("id").asText())
                .put("officialRuntimeSessionId", chat.get("runtimeSessionId").asText())
                .put("engine", prepared.get("engine").asText()).put("createdAt", createdAt);
        if (managed) link.put("runner", "managed");
        officialId(link);
        return new SessionSnapshot(link, origin, true);
    }

    private static void requireSameOrigin(SessionSnapshot snapshot, boolean debug, String plazaRelease) {
        boolean sameOrigin = debug || plazaRelease != null
                ? snapshot.matchesOrigin(plazaRelease) : snapshot.origin() == null;
        if (!sameOrigin)
            throw Jdbc.fail(409, "IDEMPOTENCY_CONFLICT");
    }

    // Origin and managed binding are server-side evidence, never fields accepted from a client.
    record SessionSnapshot(JsonNode link, String origin, boolean checkedOnCreate) {
        SessionSnapshot(JsonNode link, String origin) { this(link, origin, false); }
        boolean debug() {
            return "origin:debug".equals(origin) || "origin:python_debug".equals(origin);
        }

        boolean matchesOrigin(String release) {
            return release == null ? debug() : ("origin:plaza:" + release).equals(origin);
        }
    }

    public JsonNode session(WorkspacePrincipal principal, String id) throws Exception {
        return sessionSnapshot(principal, id).link();
    }

    SessionSnapshot sessionSnapshot(WorkspacePrincipal principal, String id) throws Exception {
        return sessionSnapshot(principal, id, false);
    }

    private SessionSnapshot sessionSnapshot(WorkspacePrincipal principal, String id, boolean creating) throws Exception {
        try (var connection = db.connection();
                var statement =
                        connection.prepareStatement(
                                """
                                SELECT s.official_session_id,s.official_agent_id,s.official_chat_id,
                                       s.official_runtime_session_id,s.agent_id,s.configuration_revision,
                                       s.engine,s.created_at,m.request_sha256 AS route_digest,
                                       m.delivery_status AS route_status,o.request_key AS origin,
                                       o.delivery_status AS origin_status
                                  FROM studio_agent_session_view s
                                  LEFT JOIN studio_agent_delivery_view m
                                    ON m.tenant_id=s.tenant_id AND m.workspace_id=s.workspace_id AND m.user_id=s.user_id
                                   AND m.session_id=s.session_id AND m.request_key='origin:managed'
                                  LEFT JOIN studio_agent_delivery_view o
                                    ON o.tenant_id=s.tenant_id AND o.workspace_id=s.workspace_id AND o.user_id=s.user_id
                                   AND o.session_id=s.session_id
                                   AND (o.request_key IN ('origin:debug','origin:python_debug')
                                        OR o.request_key LIKE 'origin:plaza:%')
                                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.session_id=?
                                """)) {
            bind(statement, principal);
            statement.setString(4, id);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new ConfigurationStore.Failure(404, "SESSION_NOT_FOUND");
                // Never re-register a deleted session on an idempotency-key replay.
                if ("deleted".equals(rows.getString("origin_status"))) {
                    if (creating) throw Jdbc.fail(409, "SESSION_DELETED");
                    throw Jdbc.fail(404, "SESSION_NOT_FOUND");
                }
                var session = ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", id)
                        .put("agentId", rows.getString("agent_id"))
                        .put(
                                "configurationRevision",
                                Long.toString(rows.getLong("configuration_revision")))
                        .put("officialSessionId", rows.getString("official_session_id"))
                        .put("officialAgentId", rows.getString("official_agent_id"))
                        .put("officialChatId", rows.getString("official_chat_id"))
                        .put(
                                "officialRuntimeSessionId",
                                rows.getString("official_runtime_session_id"))
                        .put("engine", rows.getString("engine"))
                        .put("createdAt", rows.getString("created_at"));
                if (official != null && session.hasNonNull("officialSessionId")) {
                    routing.restore(principal, session, rows.getString("route_status"), rows.getString("route_digest"));
                    officialId(session);
                }
                String origin = "acknowledged".equals(rows.getString("origin_status")) ? rows.getString("origin") : null;
                // A session can have only one origin. Conflicting markers are never a grant.
                if (rows.next()) throw Jdbc.fail(409, "SESSION_LINK_CONFLICT");
                return new SessionSnapshot(session, origin);
            }
        }
    }

    public JsonNode events(WorkspacePrincipal principal, String id, String after) throws Exception {
        if (after != null && !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var link = session(principal, id);
        var selected = routing.forSession(link);
        String officialId = officialId(link);
        var events = selected.controlHistory(principal, officialId, after == null ? "0" : after);
        for (var event : events)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, id, events);
        // The gateway's control log includes token deltas. Only this read proves sequence continuity.
        if (observations != null && selected.mode().scoped()
                && (after == null || "0".equals(after))) observations.observe(principal, link, events);
        return events;
    }

    public JsonNode evidence(WorkspacePrincipal principal, String id) throws Exception {
        var link = session(principal, id);
        var selected = routing.forSession(link);
        officialId(link);
        var result = ConfigurationStore.JSON.createObjectNode();
        result.set("session", link);
        result.set(
                "configuration",
                configurations.get(
                        principal,
                        link.path("agentId").asText(),
                        Long.parseLong(link.path("configurationRevision").asText())));
        result.set("officialEvents", events(principal, id, "0"));
        // Data-plane evidence retains original run IDs/payloads which the CP projection omits.
        // Both logs remain owned by the official Service; this is a scoped read-through.
        var raw = selected.runtimeHistory(principal, link.path("officialRuntimeSessionId").asText(), "0");
        for (var event : raw)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, id, raw);
        result.set("runtimeEvents", raw);
        if (observations != null && !selected.mode().scoped()) observations.observe(principal, link, raw);
        return result;
    }

    public java.io.InputStream stream(WorkspacePrincipal principal, String id, String after)
            throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var link = session(principal, id);
        return routing.forSession(link).stream(
                principal,
                "/api/v1/sessions/"
                        + officialId(link)
                        + "/events/stream?after="
                        + after);
    }

    public JsonNode send(WorkspacePrincipal principal, String id, String key, String text)
            throws Exception {
        return send(principal, id, key, text, null);
    }

    public JsonNode send(WorkspacePrincipal principal, String id, String key, String text,
            ArrayNode files) throws Exception {
        return send(principal, id, key, text, files, null);
    }

    public JsonNode send(WorkspacePrincipal principal, String id, String key, String text,
            ArrayNode files, PythonAnalysis.Turn python) throws Exception {
        return dispatch(principal, principal, id, key, text, files, python, false);
    }

    /** Scoped UI matches the authenticated inbound event, never a guessed latest Run. */
    public JsonNode sendWorkbench(WorkspacePrincipal principal, String id, String key, String text,
            ArrayNode files, PythonAnalysis.Turn python) throws Exception {
        return dispatch(principal, principal, id, key, text, files, python, true);
    }

    public JsonNode sendGranted(WorkspacePrincipal owner, WorkspacePrincipal consumer,
            String id, String key, String text) throws Exception {
        return sendGranted(owner, consumer, id, key, text, null);
    }

    public JsonNode sendGranted(WorkspacePrincipal owner, WorkspacePrincipal consumer,
            String id, String key, String text, ArrayNode files) throws Exception {
        requireGrantedScope(owner, consumer);
        return dispatch(owner, consumer, id, key, text, files, null, false);
    }

    public record Submission(String sessionId, JsonNode receipt) {}

    /** Use the same verified revision and binding until this HTTP request ends. */
    public Submission submitWorkbench(ConfigurationStore.Revision revision, String sessionId, String release,
            String sessionKey, String turnKey, String text, ArrayNode files, PythonAnalysis.Turn python,
            boolean async) throws Exception {
        var principal = revision.owner();
        var saved = revision.saved();
        boolean debug = release == null;
        if (!debug) RequestFields.uuid(release);
        SessionSnapshot snapshot;
        if (sessionId == null) {
            snapshot = openSession(principal, principal, saved, sessionKey, python, debug, release,
                    debug ? null : revision.registration());
        } else {
            snapshot = resume(principal, sessionId, saved, release);
        }
        JdbcTiming.mark(sessionId == null ? TurnPhase.CREATE : TurnPhase.RESUME);
        String id = snapshot.link().get("id").asText();
        var receipt = dispatch(principal, principal, id, turnKey, text, files, python, async, snapshot, saved, null);
        return new Submission(id, receipt);
    }

    private SessionSnapshot resume(WorkspacePrincipal principal, String sessionId, JsonNode saved,
            String release) throws Exception {
            boolean debug = release == null;
            var snapshot = sessionSnapshot(principal, RequestFields.uuid(sessionId));
            var link = snapshot.link();
            if (!link.path("agentId").equals(saved.get("id")))
                throw Jdbc.fail(debug ? 409 : 404, debug ? "SESSION_AGENT_MISMATCH" : "SESSION_NOT_FOUND");
            if (!snapshot.matchesOrigin(release)) throw Jdbc.fail(404, "SESSION_NOT_FOUND");
            if (link.path("configurationRevision").asLong() != saved.get("revision").asLong())
                throw Jdbc.fail(debug ? 409 : 404, debug ? "SESSION_CONFIGURATION_CHANGED" : "SESSION_NOT_FOUND");
            if (!matchesEngine(saved.get("definition"), link.path("engine").asText()))
                throw Jdbc.fail(409, "SESSION_ENGINE_MISMATCH");
            return snapshot;
    }

    private ArrayNode validateTurnFiles(boolean managed, boolean nativeDebug, boolean pythonDebug,
            ArrayNode files, PythonAnalysis.Turn python) {
        if (managed && !nativeDebug) {
            if (python != null) throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
            if (files != null && !files.isEmpty()) throw Jdbc.fail(422, "AGENTSCOPE_NATIVE_FILES_UNSUPPORTED");
            // Older clients request output tools on every text turn. Issue no grant here.
            files = null;
        }
        if (python != null && !nativeDebug && !pythonDebug)
            throw Jdbc.fail(403, "PYTHON_DEBUG_SESSION_REQUIRED");
        if (files != null && (!scopedSessions() || sessionFiles == null))
            throw Jdbc.fail(409, "SESSION_FILES_DISABLED");
        return files;
    }

    /** Commit the session origin and delivery claim before returning a pending ticket.
     * No worker owns a JDBC connection while calling the external runtime. */
    public ObjectNode startWorkbench(ConfigurationStore.Revision revision, String existing, String release,
            String sessionKey, String turnKey, String clientKey, String text, ArrayNode files,
            PythonAnalysis.Turn python) throws Exception {
        var owner = revision.owner();
        var saved = revision.saved();
        boolean first = existing == null;
        boolean debug = release == null;
        if (!debug) RequestFields.uuid(release);
        requireKey(sessionKey);
        requireKey(turnKey);
        requireMessage(text);
        String id = first ? sessionId(owner, sessionKey) : RequestFields.uuid(existing);
        var selected = routing.select(saved.path("definition"));
        boolean managed = selected != official;
        boolean pythonDebug = debug && (python != null || managed && nativeTools != null);
        var runtime = ApplicationRuntime.from(saved.path("definition"), selected.mode());
        String origin = !debug ? "origin:plaza:" + release : pythonDebug ? "origin:python_debug" : "origin:debug";
        String created = Instant.now().toString();
        var snapshot = first ? null : resume(owner, id, saved, release);
        if (!first) {
            officialId(snapshot.link());
            if (routing.forSession(snapshot.link()) != selected) throw Jdbc.fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
        }
        boolean allowsScripts = first ? pythonDebug : "origin:python_debug".equals(snapshot.origin());
        var attachments = validateTurnFiles(managed, managed && nativeTools != null && allowsScripts,
                allowsScripts, files, python);
        String hash = turnHash(text, attachments, python);
        var ticket = WorkbenchDispatch.pending(id, clientKey,
                saved.at("/definition/presentation/versionId").asText(saved.path("id").asText()));
        try {
            if (first) {
                var reserve = reserveSession(owner, saved.get("id").asText(), saved.get("revision").asLong(),
                        id, managed, origin, created, runtime.engine);
                db.tx(c -> {
                    reserve.run(c);
                    return insertClaim(c, owner, id, turnKey, hash);
                });
            } else claimDelivery(owner, id, turnKey, hash);
        } catch (SQLException duplicate) {
            if (!Set.of("23000", "23505").contains(duplicate.getSQLState())) throw duplicate;
            resume(owner, id, saved, release);
            var match = db.read(c -> Jdbc.one(c, """
                    SELECT request_sha256 FROM studio_agent_delivery_view WHERE tenant_id=? AND workspace_id=?
                     AND user_id=? AND session_id=? AND request_key=?
                    """, owner.tenantId(), owner.workspaceId(), owner.userId(), id, turnKey));
            if (match == null || !hash.equals(Jdbc.text(match,"request_sha256"))) throw Jdbc.fail(409, "IDEMPOTENCY_CONFLICT");
            return ticket;
        }
        JdbcTiming.mark(TurnPhase.CLAIM);
        workbench.schedule(owner, id, turnKey, hash, () -> {
            SessionSnapshot target = snapshot;
            if (first) {
                try {
                    var pin = register(owner, owner, saved,
                            debug ? Preparation.DEFERRED_DEBUG : Preparation.SESSION,
                            debug ? null : revision.registration(), python);
                    target = linkSession(owner, saved, id, origin, created, pin, selected, runtime);
                } catch (Exception error) {
                    workbench.reject(owner, id, turnKey, hash, error);
                    throw error;
                }
            }
            JdbcTiming.mark(first ? TurnPhase.CREATE : TurnPhase.RESUME);
            var receipt = dispatch(owner, owner, id, turnKey, text, attachments, python, true, target, saved, hash);
            // dispatch has committed the actual admission. The tab may already have closed.
            if (first && sessionHistory != null) sessionHistory.firstAccepted(owner, target.link(), text);
            return receipt;
        });
        return ticket;
    }

    private JsonNode dispatch(WorkspacePrincipal owner, WorkspacePrincipal principal,
            String id, String key, String text, ArrayNode files, PythonAnalysis.Turn python,
            boolean workbench) throws Exception {
        return dispatch(owner, principal, id, key, text, files, python, workbench, null, null, null);
    }

    private JsonNode dispatch(WorkspacePrincipal owner, WorkspacePrincipal principal,
            String id, String key, String text, ArrayNode files, PythonAnalysis.Turn python,
            boolean workbench, SessionSnapshot verified, JsonNode revision, String claimedHash) throws Exception {
        if (claimedHash == null) {
            requireKey(key);
            requireMessage(text);
        }
        var snapshot = verified != null ? verified : sessionSnapshot(principal, id);
        var link = snapshot.link();
        var selected = routing.forSession(link);
        String officialSession = officialId(link);
        boolean managed = selected != official;
        boolean fromReceipt = selected.scoped() || managed && workbench;
        boolean pythonDebug = scopedSessions() && "origin:python_debug".equals(snapshot.origin());
        boolean nativeDebug = managed && nativeTools != null && owner.equals(principal) && pythonDebug;
        boolean claimed = claimedHash != null;
        if (!claimed) files = validateTurnFiles(managed, nativeDebug, pythonDebug, files, python);
        String hash = claimed ? claimedHash : turnHash(text, files, python);
        if (!claimed) try {
            claimDelivery(principal, id, key, hash);
        } catch (SQLException e) {
            if (!Set.of("23000", "23505").contains(e.getSQLState())) throw e;
            try (var connection = db.connection();
                    var statement =
                            connection.prepareStatement(
                                    "SELECT"
                                        + " tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json"
                                        + " FROM studio_agent_delivery_view WHERE tenant_id=? AND"
                                        + " workspace_id=? AND user_id=? AND session_id=? AND"
                                        + " request_key=?")) {
                bind(statement, principal);
                statement.setString(4, id);
                statement.setString(5, key);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next() || !hash.equals(rows.getString("request_sha256")))
                        throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
                    if ("acknowledged".equals(rows.getString("delivery_status")))
                        return KnowledgeTurns.publicReceipt(ConfigurationStore.JSON.readTree(
                                RelationalValues.read(connection, rows.getObject("receipt_json"))));
                    if (!"not_dispatched".equals(rows.getString("delivery_status")))
                        throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
                }
            }
            db.tx(con -> {
                DebugSessionHistory.lockVisible(con, principal, id);
                if (Jdbc.update(con, """
                        UPDATE studio_agent_delivery_view SET delivery_status='dispatching'
                         WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                           AND request_key=? AND request_sha256=? AND delivery_status='not_dispatched'
                        """, principal.tenantId(), principal.workspaceId(), principal.userId(), id, key, hash) != 1)
                    throw Jdbc.fail(409, "DELIVERY_RESULT_UNKNOWN");
                return null;
            });
        }
        JdbcTiming.mark(TurnPhase.CLAIM);
        long before = 0;
        ObjectNode metadata = ConfigurationStore.JSON.createObjectNode();
        var turn = ConfigurationStore.JSON.createObjectNode();
        ApplicationRuntime runtime;
        NativeToolTurns.Grant grant = null;
        try {
            runtime = ApplicationRuntime.byEngine(link.path("engine").textValue());
            if (!snapshot.checkedOnCreate()) runtime.checkCatalog(selected, python != null);
            if (claimed) this.workbench.requireActive(principal, link, snapshot.origin(), key, hash);
            if (python != null) python.requireCurrent(owner, db);
            if (!fromReceipt) {
                for (var event : runtimePage(principal, link, "0", false, false).events())
                    before = Math.max(before, event.path("seq").asLong());
            }
            JdbcTiming.mark(TurnPhase.CURSOR);
            // Reuse the verified, frozen revision for both retrieval and native tools in this turn.
            JsonNode saved = revision;
            if (saved == null && (nativeDebug || configurations.knowledge() != null))
                saved = configurations.get(owner, link.get("agentId").asText(), link.get("configurationRevision").asLong());
            turn.put("message", knowledge.prepare(owner, principal, link, key, text, metadata, saved));
            if (files != null) {
                String runId = UUID.nameUUIDFromBytes(("studio-files/" + id + "/" + key + "/" + hash)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                turn.putObject("fileContext").put("runId", runId)
                        .set("attachments", sessionFiles.begin(principal, managed ? link.get("officialRuntimeSessionId").asText() : officialSession, runId, files));
            }
            if (python != null) python.bind(link, key, turn, metadata);
            if (nativeDebug) {
                var definition = saved.path("definition");
                String entry = definition.path("entryMemberKey").asText();
                JsonNode compiled = ConfigurationStore.JSON.createObjectNode();
                for (var member : definition.path("members"))
                    if (entry.equals(member.path("key").textValue()) && !member.path("skills").isEmpty())
                        compiled = compiler.compile(owner, saved);
                grant = nativeTools.stage(owner, link, key, entry, turn, compiled);
            }
            JdbcTiming.mark(TurnPhase.CONTEXT);
            metadata.put("requestKey", key).put("submittedAt", Instant.now().toString());
            if (!fromReceipt) metadata.put("beforeSequence", Long.toString(before));
            // claimDelivery already made this request durable. Only knowledge callbacks need the
            // private metadata before dispatch. Persist ordinary UI metadata once, with the ACK.
            if (!workbench || metadata.has("knowledgeTurn")) {
                String serialized =
                        ConfigurationStore.JSON.writeValueAsString(Map.of("studio", metadata));
                db.tx(
                        tx -> {
                            if (Jdbc.update(
                                            tx,
                                            "UPDATE studio_agent_delivery_view SET receipt_json=? WHERE"
                                                + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                                + " session_id=? AND request_key=? AND request_sha256=? AND delivery_status='dispatching'",
                                            Jdbc.document(tx, serialized),
                                            principal.tenantId(),
                                            principal.workspaceId(),
                                            principal.userId(),
                                            id,
                                            key, hash)
                                    != 1)
                                throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
                            return null;
                        });
            }
        } catch (Exception e) {
            if (claimed) this.workbench.reject(principal, id, key, hash, e);
            else try (var connection = db.connection();
                    var statement =
                            connection.prepareStatement(
                                    "UPDATE studio_agent_delivery_view SET delivery_status='not_dispatched'"
                                        + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND"
                                        + " session_id=? AND request_key=? AND"
                                        + " delivery_status='dispatching'")) {
                bind(statement, principal);
                statement.setString(4, id);
                statement.setString(5, key);
                statement.executeUpdate();
            }
            if (e instanceof ConfigurationStore.Failure failure
                    && (nativeDebug || files != null || python != null || failure.getMessage().startsWith("KNOWLEDGE_")
                            || failure.getMessage().startsWith("AGENT_RUNTIME_"))) throw failure;
            throw new ConfigurationStore.Failure(503, "OFFICIAL_EVIDENCE_UNAVAILABLE");
        }
        JdbcTiming.mark(TurnPhase.SAVE);
        JsonNode receipt;
        try {
            receipt =
                    selected.request(
                            principal,
                            "POST",
                            "/api/v1/chats/" + link.path("officialChatId").asText() + "/turns",
                            turn);
        } catch (Exception e) {
            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
        }
        JdbcTiming.mark(TurnPhase.DISPATCH);
        if (!runtime.matchesTurn(receipt, selected.mode(), link.path("officialChatId").asText(),
                        officialSession, link.path("officialRuntimeSessionId").asText())
                || !managed && files != null && !turn.at("/fileContext/runId").equals(receipt.get("runId"))
                || !managed && python != null && !turn.at("/scriptContext/grantId").equals(receipt.get("runId")))
            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
        if (fromReceipt) {
            // The official service provides the sequence of this exact durable user.message.
            // Do not infer it from the previous session tail, even under concurrent sends.
            String seq = receipt.path("inputEventSeq").asText("");
            if (!seq.matches("[1-9][0-9]{0,18}"))
                throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
            try {
                metadata.put("beforeSequence", Long.toString(Long.parseLong(seq) - 1));
            } catch (NumberFormatException invalid) {
                throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
            }
        }
        if (receipt instanceof ObjectNode object) object.set("studio", metadata);
        {
            db.tx(
                    tx -> {
                        if (metadata.has("knowledgeTurn") && receipt instanceof ObjectNode object) {
                            var current = KnowledgeTurns.delivery(tx, principal, id, key,
                                    metadata.path("knowledgeTurn").asText());
                            if (fromReceipt && current.path("studio") instanceof ObjectNode stored)
                                stored.set("beforeSequence", metadata.get("beforeSequence"));
                            object.set("studio", current.get("studio"));
                        }
                        String serialized = ConfigurationStore.JSON.writeValueAsString(receipt);
                        if (Jdbc.update(
                                        tx,
                                        "UPDATE studio_agent_delivery_view SET"
                                            + " delivery_status='acknowledged',receipt_json=? WHERE"
                                            + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                            + " session_id=? AND request_key=? AND request_sha256=? AND delivery_status='dispatching'",
                                        Jdbc.document(tx, serialized),
                                        principal.tenantId(),
                                        principal.workspaceId(),
                                        principal.userId(),
                                        id,
                                        key, hash)
                                != 1)
                            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
                        return null;
                    });
        }
        if (grant != null) grant.admitted.complete(receipt.deepCopy());
        return KnowledgeTurns.publicReceipt(receipt);
    }

    public JsonNode cancel(WorkspacePrincipal principal, String id, String runId) throws Exception {
        if (runId == null || !runId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new ConfigurationStore.Failure(400, "RUN_ID_REQUIRED");
        var link = session(principal, id);
        var selected = routing.forSession(link);
        officialId(link);
        if (nativeTools != null && selected != official) nativeTools.revoke(principal, id, runId);
        // This records delivery of one cancellation intent, not a second Run state machine.
        // An absent ACK cannot justify posting the interrupt again, even after process restart.
        String key = "cancel:" + ConfigurationStore.hash(runId).substring(0, 56),
                hash = ConfigurationStore.hash("user.interrupt:" + runId);
        return dispatchOnce(principal, id, key, hash, "CANCEL_RESULT_UNKNOWN",
                () -> selected.runtimeRequest(
                            principal,
                            "POST",
                            "/api/sessions/"
                                    + link.path("officialRuntimeSessionId").asText()
                                    + "/events",
                            ConfigurationStore.JSON.valueToTree(
                                    Map.of(
                                            "events",
                                            List.of(
                                                    Map.of(
                                                            "type",
                                                            "user.interrupt",
                                                            "payload",
                                                            Map.of("run_id", runId)))))));
    }

    /** The gateway holds the source only while the exact confirmation is pending. */
    public JsonNode previewPython(WorkspacePrincipal principal, String id, String runId,
            String confirmationId) throws Exception {
        var link = session(principal,id);
        var selected = routing.forSession(link);
        String runtimeId = officialId(link);
        if (selected != official && nativeTools != null) {
            var ticket = nativeTools.current(principal, id, runId, confirmationId);
            return ConfigurationStore.JSON.createObjectNode().put("code", ticket.code())
                    .put("approvalId", confirmationId).put("runId", runId)
                    .put("inputSha256", ConfigurationStore.hash(ticket.code()));
        }
        if (!selected.scoped() || analysis == null || !pythonSession(principal,id,link.get("agentId").asText(),
                link.get("configurationRevision").asLong()))
            throw Jdbc.fail(404, "PYTHON_PREVIEW_UNAVAILABLE");
        var ticket = ToolConfirmations.current(link, runtimeEvents(principal,id,"0"),runId,confirmationId);
        if (!"studio_python".equals(ticket.get("toolName").textValue()))
            throw Jdbc.fail(404, "PYTHON_PREVIEW_UNAVAILABLE");
        var response = selected.runtimeRequest(principal,"GET",
                "/api/sessions/" + runtimeId + "/python-approvals/" + confirmationId + "?runId=" + runId, null);
        return ToolConfirmations.checkedPreview(ticket,response);
    }

    public JsonNode decide(WorkspacePrincipal principal, String id, String runId,
            String confirmationId, JsonNode body) throws Exception {
        if (!ToolConfirmations.DECISION.valid(body))
            throw new ConfigurationStore.Failure(400, "INVALID_TOOL_DECISION");
        var link = session(principal, id);
        var selected = routing.forSession(link);
        officialId(link);
        boolean approve = "approve".equals(body.path("decision").asText());
        String key = "decision:" + confirmationId;
        String hash = ConfigurationStore.hash("tool:" + runId + ":" + confirmationId + ":" + approve);
        var prior = previous(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN");
        if (prior != null) return prior;
        if (selected != official && nativeTools != null && nativeTools.hasApproval(confirmationId)) {
            var pending = nativeTools.current(principal, id, runId, confirmationId);
            var acknowledged = dispatchOnce(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN", pending::receipt);
            pending.decision().complete(approve);
            return acknowledged;
        }
        var ticket = ToolConfirmations.current(link, runtimeEvents(principal, id, "0"), runId, confirmationId);
        return dispatchOnce(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN", () -> {
            boolean script = "studio_python".equals(ticket.path("toolName").asText());
            if (script) {
                if (!selected.scoped() || analysis == null) throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
                // A gateway can resume and call back before its decision response reaches us.
                // Persist the approved source digest before handing it the decision.
                if (approve) db.tx(c -> {
                    var approved = ConfigurationStore.JSON.createObjectNode();
                    approved.set("inputSha256", ticket.get("inputSha256"));
                    approved.set("expiresAt", ticket.get("expiresAt"));
                    if (Jdbc.update(c, """
                            UPDATE studio_agent_delivery_view SET receipt_json=?
                             WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                               AND request_key=? AND request_sha256=? AND delivery_status='dispatching'
                            """, Jdbc.document(c, Jdbc.json(approved)), principal.tenantId(),
                            principal.workspaceId(), principal.userId(), id, key, hash) != 1)
                        throw Jdbc.fail(409, "TOOL_DECISION_RESULT_UNKNOWN");
                    return null;
                });
            }
            var receipt = ToolConfirmations.receipt(selected.runtimeRequest(principal, "POST",
                        "/api/sessions/" + link.path("officialRuntimeSessionId").asText() + "/events",
                        ToolConfirmations.request(ticket, approve)), ticket, approve);
            if (script && approve) {
                ((ObjectNode) receipt).set("inputSha256", ticket.get("inputSha256"));
                ((ObjectNode) receipt).set("expiresAt", ticket.get("expiresAt"));
            }
            return receipt;
        });
    }

    private JsonNode previous(WorkspacePrincipal principal, String id, String key, String hash,
            String unknown) throws Exception {
        try (var connection = db.connection();
                var st = connection.prepareStatement(
                        "SELECT request_sha256,delivery_status,receipt_json FROM studio_agent_delivery_view"
                        + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=? AND request_key=?")) {
            bind(st, principal);
            st.setString(4, id);
            st.setString(5, key);
            try (var row = st.executeQuery()) {
                if (!row.next()) return null;
                if (!hash.equals(row.getString("request_sha256")))
                    throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
                if ("acknowledged".equals(row.getString("delivery_status")))
                    return ConfigurationStore.JSON.readTree(
                            RelationalValues.read(connection, row.getObject("receipt_json")));
                throw new ConfigurationStore.Failure(409, unknown);
            }
        }
    }

    private static void requireMessage(String text) {
        if (text == null || text.isBlank() || text.length() > 32768 || text.contains(KnowledgeTurns.PREFIX)
                || text.contains(NativeToolTurns.PREFIX))
            throw new ConfigurationStore.Failure(400, "INVALID_MESSAGE");
    }

    private static String turnHash(String text, ArrayNode files, PythonAnalysis.Turn python) throws Exception {
        String payloadHash = files == null ? ConfigurationStore.hash(text)
                : ConfigurationStore.hash("session-files/v1/" + ConfigurationStore.JSON.writeValueAsString(List.of(text, files)));
        return python == null ? payloadHash : python.requestHash(payloadHash);
    }

    private void claimDelivery(WorkspacePrincipal principal, String id, String key, String hash) throws Exception {
        db.tx(con -> {
            DebugSessionHistory.lockVisible(con, principal, id);
            return insertClaim(con, principal, id, key, hash);
        });
    }

    private static int insertClaim(Connection con, WorkspacePrincipal principal, String id, String key,
            String hash) throws Exception {
            return Jdbc.update(con, """
                        INSERT INTO studio_agent_delivery_view
                          (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                         VALUES (?,?,?,?,?,?,'dispatching',NULL)
                        """, principal.tenantId(), principal.workspaceId(), principal.userId(), id, key, hash);
    }

    /** Claim before I/O, release the connection during I/O, and never repeat an uncertain delivery. */
    private JsonNode dispatchOnce(WorkspacePrincipal principal, String id, String key, String hash,
            String unknown, java.util.concurrent.Callable<JsonNode> dispatch) throws Exception {
        try {
            claimDelivery(principal, id, key, hash);
        } catch (SQLException e) {
            if (!Set.of("23000", "23505").contains(e.getSQLState())) throw e;
            var prior = previous(principal, id, key, hash, unknown);
            if (prior == null) throw e;
            return prior;
        }
        try {
            var receipt = dispatch.call();
            {
                String serialized = ConfigurationStore.JSON.writeValueAsString(receipt);
                db.tx(
                        tx -> {
                            if (Jdbc.update(
                                            tx,
                                            "UPDATE studio_agent_delivery_view SET"
                                                + " delivery_status='acknowledged',receipt_json=?"
                                                + " WHERE tenant_id=? AND workspace_id=? AND"
                                                + " user_id=? AND session_id=? AND request_key=?"
                                                + " AND delivery_status='dispatching'",
                                            Jdbc.document(tx, serialized),
                                            principal.tenantId(),
                                            principal.workspaceId(),
                                            principal.userId(),
                                            id,
                                            key)
                                    != 1)
                                throw new ConfigurationStore.Failure(409, unknown);
                            return null;
                        });
            }
            return receipt;
        } catch (Exception uncertain) {
            throw new ConfigurationStore.Failure(409, unknown);
        }
    }

    private void requireGrantedScope(WorkspacePrincipal resource, WorkspacePrincipal runtime)
            throws Exception {
        if (resource == null
                || runtime == null
                || !resource.tenantId().equals(runtime.tenantId())
                || !resource.workspaceId().equals(runtime.workspaceId())
                || resource.userId().equals(runtime.userId()))
            throw new ConfigurationStore.Failure(403, "GRANTED_RUNTIME_SCOPE_INVALID");
        try {
            if (!UUID.fromString(runtime.userId()).toString().equals(runtime.userId()))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw new ConfigurationStore.Failure(403, "GRANTED_CONSUMER_ID_INVALID");
        }
        // Legacy static workspace mappings can collapse users into one official identity.
        if (!official.scope(runtime).path("dynamic").asBoolean())
            throw new ConfigurationStore.Failure(503, "GRANTED_RUNTIME_REQUIRES_ISOLATED_SCOPE");
    }

    public JsonNode closeSandbox(WorkspacePrincipal principal, String id) throws Exception {
        if (!official.scoped()) throw new ConfigurationStore.Failure(405, "METHOD_NOT_ALLOWED");
        var link = session(principal, id);
        if (!routing.forSession(link).scoped()) throw Jdbc.fail(405, "METHOD_NOT_ALLOWED");
        String sessionId = officialId(link);
        var result = official.request(principal, "DELETE", "/api/v1/sessions/" + sessionId, null);
        if (!"closed".equals(result.path("status").asText()))
            throw new ConfigurationStore.Failure(502, "SANDBOX_CLEANUP_UNCONFIRMED");
        return ConfigurationStore.JSON.createObjectNode().put("status", "closed");
    }

    private String officialId(JsonNode session) {
        if (session.path("officialSessionId").isNull())
            throw new ConfigurationStore.Failure(409, "SESSION_PROVISIONING_RESULT_UNKNOWN");
        String id = session.path("officialSessionId").asText();
        if (!routing.forSession(session).mode().matches(id, session.path("officialRuntimeSessionId").textValue()))
            throw new ConfigurationStore.Failure(409, "SANDBOX_SESSION_MODE_MISMATCH");
        return id;
    }

    private static void requireKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
            throw new ConfigurationStore.Failure(400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    private static void bind(PreparedStatement statement, WorkspacePrincipal principal)
            throws SQLException {
        statement.setString(1, principal.tenantId());
        statement.setString(2, principal.workspaceId());
        statement.setString(3, principal.userId());
    }
}
