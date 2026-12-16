package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.PythonAnalysis;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.RelationalValues;
import io.agentstudio.platform.resources.Resources;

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
        return expected == ApplicationRuntime.AGENTSCOPE
                ? isAgentScopeEngine(engine)
                : expected.engine.equals(engine);
    }

    private final Jdbc db;
    private final ConfigurationStore configurations;
    private final DefinitionCompiler compiler;
    private final OfficialServiceClient official;
    final KnowledgeTurns knowledge;
    private OfficialMemoryProjection memoryProjection;
    private OfficialRunExport observations;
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
    }

    private SessionFiles sessionFiles;
    private PythonAnalysis analysis;

    public void pythonAnalysis(PythonAnalysis analysis) {
        this.analysis = Objects.requireNonNull(analysis);
    }

    public boolean pythonEnabled(WorkspacePrincipal owner, JsonNode saved) throws Exception {
        if (!scopedSessions() || analysis == null || !analysis.enabled(owner, saved)) return false;
        var catalog = official.request("GET", "/api/v1/runtimes", null);
        return ApplicationRuntime.from(saved.path("definition")).available(catalog, official.mode())
                && catalog.path("pythonAnalysis").booleanValue();
    }

    public PythonAnalysis.Turn pythonTurn(WorkspacePrincipal owner, JsonNode saved, JsonNode mode)
            throws Exception {
        if (mode == null) return null;
        if (!pythonEnabled(owner, saved)) throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
        return analysis.permit(owner, saved, mode);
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
        requireSupported(saved.path("definition"));
        ApplicationRuntime.from(saved.path("definition")).requireAvailable(official);
        compiler.compile(principal, saved);
    }

    private void requireSupported(JsonNode definition) {
        if (!official.scoped()) return;
        if (definition.path("members").size() > 1
                || "multi".equals(definition.at("/presentation/kind").asText())
                || !"single".equals(definition.at("/execution/collaboration").asText("single")))
            throw new ConfigurationStore.Failure(422, "SANDBOX_UNSUPPORTED_TEAM");
        for (var member : definition.path("members")) {
            var ui = definition.at("/presentation/members").path(member.path("key").asText());
            if (!member.path("memoryBindings").isEmpty() || !ui.path("memoryResourceIds").isEmpty()
                    || !"off".equals(ui.path("memoryWrite").asText("off")))
                throw new ConfigurationStore.Failure(422, "SANDBOX_UNSUPPORTED_MEMORY");
        }
        if (io.agentstudio.platform.validation.RuntimePolicy.needsStrategy(definition))
            throw new ConfigurationStore.Failure(422, "SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY");
    }

    public JsonNode runtimeEvents(WorkspacePrincipal principal, String id, String after)
            throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var link = session(principal, id);
        officialId(link);
        var raw =
                official.runtimeRequest(
                        principal,
                        "GET",
                        "/api/sessions/"
                                + link.path("officialRuntimeSessionId").asText()
                                + "/events?after="
                                + after,
                        null);
        for (var event : raw)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, id, raw);
        if (observations != null && "0".equals(after)) observations.observe(principal, link, raw);
        return raw;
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
        return register(resourcePrincipal, principal, saved, false);
    }

    /** Internal, server-constructed definition. Never resolve it through user application links. */
    JsonNode registerBuilder(WorkspacePrincipal principal, JsonNode saved) throws Exception {
        if (!BuilderRuntime.knownDefinition(saved))
            throw new ConfigurationStore.Failure(409, "BUILDER_DEFINITION_MISMATCH");
        return register(principal, principal, saved, true);
    }

    private JsonNode register(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            JsonNode saved,
            boolean builder)
            throws Exception {
        String agentId = saved.path("id").asText();
        long revision = saved.path("revision").asLong();
        requireSupported(saved.path("definition"));
        var runtime = builder
                ? ApplicationRuntime.AGENTSCOPE
                : ApplicationRuntime.from(saved.path("definition"));
        runtime.requireAvailable(official);
        var scope = official.scope(principal);
        ObjectNode definition = compiler.compile(resourcePrincipal, saved).deepCopy();
        if (builder) {
            // This internal one-shot chat has no memory resources. Only the Builder store
            // persists its draft. Do not ask the model to extract another copy after the turn.
            ((ObjectNode) definition.path("definitionFiles")).put(BuilderRuntime.NO_MEMORY_FILE, "1");
        }
        String agentKey =
                (builder ? "studio-builder-" : "studio-")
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
        synchronized (PREPARATION_LOCKS.forKey(agentKey)) {
            String stableId =
                    UUID.nameUUIDFromBytes(
                                    agentKey.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                            .toString();
            // Existing sessions retain their original official IDs from before deterministic
            // registration.
            if (!builder) {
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
            try {
                registered = official.request(principal, "GET", "/api/v1/agents/" + stableId, null);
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
                registered = official.request(principal, "POST", "/api/v1/agents", create, runtime);
                // Only a new registration reports the override. A subsequent GET can reflect
                // the gateway's current default, which is not the pin of this revision.
                runtime.verifyReceipt(registered.path("agent"));
            }
            var agent = registered.path("agent");
            if (official.scoped()) runtime.verifyReceipt(agent);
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
                        official.request(
                                        principal,
                                        "GET",
                                        "/api/v1/agents/" + officialAgent + "/definition",
                                        null)
                                .path("definition");
            if (official.scoped()) {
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
            return ConfigurationStore.JSON
                    .createObjectNode()
                    .put("officialAgentId", officialAgent)
                    .put("officialDefinitionVersion", actual.path("version").asText())
                    .put("agentId", agentId)
                    .put("configurationRevision", Long.toString(revision))
                    .put("contentSha256", saved.path("contentSha256").asText())
                    .put("officialTenant", scope.path("officialTenant").asText())
                    .put("officialNamespace", scope.path("officialNamespace").asText())
                    .put("officialModelId", definition.path("model").asText())
                    .put("engine", runtime.engine)
                    .put("loadStatus", "registered");
        }
    }

    public JsonNode createSession(
            WorkspacePrincipal principal, String agentId, long revision, String key)
            throws Exception {
        return createSessionFor(principal, principal, agentId, revision, key, null);
    }

    /** Record the origin only at creation. No existing session can acquire this permission. */
    public JsonNode createDebugSession(WorkspacePrincipal principal, String agentId, long revision,
            String key, PythonAnalysis.Turn python) throws Exception {
        return createSessionFor(principal, principal, agentId, revision, key, python);
    }

    public boolean pythonSession(WorkspacePrincipal principal, String sessionId, String agentId,
            long revision) throws Exception {
        if (!scopedSessions()) return false;
        var row = db.read(c -> Jdbc.one(c, """
                SELECT s.official_session_id FROM studio_agent_session_view s JOIN studio_agent_delivery_view d
                  ON s.tenant_id=d.tenant_id AND s.workspace_id=d.workspace_id AND s.user_id=d.user_id
                 AND s.session_id=d.session_id AND d.request_key='origin:python_debug'
                 AND d.delivery_status='acknowledged'
                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.session_id=?
                   AND s.agent_id=? AND s.configuration_revision=?
                   AND s.official_session_id=s.official_runtime_session_id
                """, principal.tenantId(),principal.workspaceId(),principal.userId(),sessionId,agentId,revision));
        return row != null && official.mode().scopedId(Jdbc.text(row, "official_session_id"));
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
        return createSessionFor(resourcePrincipal, runtimePrincipal, agentId, revision, key, null);
    }

    private JsonNode createSessionFor(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal principal,
            String agentId,
            long revision,
            String key,
            PythonAnalysis.Turn python)
            throws Exception {
        requireKey(key);
        var saved = configurations.get(resourcePrincipal, agentId, revision);
        var scope = official.scope(principal);
        String sessionId =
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
        try {
            var existing = session(principal, sessionId);
            if (!existing.path("agentId").asText().equals(agentId)
                    || existing.path("configurationRevision").asLong() != revision)
                throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
            officialId(existing);
            return existing;
        } catch (ConfigurationStore.Failure absent) {
            if (absent.status != 404) throw absent;
        }
        if (python != null) python.requireCurrent(principal, db);
        var runtime = ApplicationRuntime.from(saved.path("definition"));
        // Register/read back a fixed definition before claiming a chat creation. A failed
        // registration has not submitted a chat or turn and must not strand this key.
        var prepared = prepareConfigurationFor(resourcePrincipal, principal, saved);
        Jdbc.Work<Void> reserve = con -> {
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
                    prepared.path("engine").asText(),
                    Instant.now().toString());
            if (python != null) {
                // ':' is reserved for server operations and cannot be supplied as a turn key.
                Jdbc.update(con, """
                        INSERT INTO studio_agent_delivery_view
                          (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                         VALUES (?,?,?,?,'origin:python_debug',?,'acknowledged',NULL)
                        """, principal.tenantId(),principal.workspaceId(),principal.userId(),sessionId,
                        ConfigurationStore.hash("python-debug/v1/" + sessionId));
            }
            return null;
        };
        try {
            if (python != null) db.tx(reserve);
            else try (var connection = db.connection()) {
                reserve.run(connection);
            }
        } catch (SQLException e) {
            if (!Set.of("23000", "23505").contains(e.getSQLState())) throw e;
            var existing = session(principal, sessionId);
            if (!existing.path("agentId").asText().equals(agentId)
                    || !existing.path("configurationRevision")
                            .asText()
                            .equals(Long.toString(revision)))
                throw new ConfigurationStore.Failure(409, "IDEMPOTENCY_CONFLICT");
            officialId(existing);
            return existing;
        }
        String officialAgent = prepared.path("officialAgentId").asText();
        ObjectNode createSession =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("tenant", scope.path("officialTenant").asText())
                        .put("namespace", scope.path("officialNamespace").asText())
                        .put("agentId", officialAgent)
                        .put("title", saved.at("/definition/name").asText());
        var chat = official.request(principal, "POST", "/api/v1/chats", createSession, runtime)
                .path("chat");
        runtime.verifyChat(chat);
        if (!runtime.matchesChat(chat, official.mode()))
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
                                    + " session_id=? AND official_session_id IS NULL")) {
            statement.setString(1, officialSession);
            statement.setString(2, officialAgent);
            statement.setString(3, chat.path("id").asText());
            statement.setString(4, chat.path("runtimeSessionId").asText());
            statement.setString(5, principal.tenantId());
            statement.setString(6, principal.workspaceId());
            statement.setString(7, principal.userId());
            statement.setString(8, sessionId);
            if (statement.executeUpdate() != 1)
                throw new ConfigurationStore.Failure(409, "SESSION_LINK_CONFLICT");
        }
        return session(principal, sessionId);
    }

    public JsonNode session(WorkspacePrincipal principal, String id) throws Exception {
        try (var connection = db.connection();
                var statement =
                        connection.prepareStatement(
                                "SELECT"
                                    + " tenant_id,workspace_id,user_id,session_id,official_session_id,official_agent_id,official_chat_id,official_runtime_session_id,agent_id,configuration_revision,engine,created_at"
                                    + " FROM studio_agent_session_view WHERE tenant_id=? AND"
                                    + " workspace_id=? AND user_id=? AND session_id=?")) {
            bind(statement, principal);
            statement.setString(4, id);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw new ConfigurationStore.Failure(404, "SESSION_NOT_FOUND");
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
                if (official != null && session.hasNonNull("officialSessionId")) officialId(session);
                return session;
            }
        }
    }

    public JsonNode events(WorkspacePrincipal principal, String id, String after) throws Exception {
        if (after != null && !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var link = session(principal, id);
        String officialId = officialId(link);
        var events =
                official.request(
                                principal,
                                "GET",
                                "/api/v1/sessions/"
                                        + officialId
                                        + "/events?after="
                                        + (after == null ? "0" : after)
                                        + "&limit=200",
                                null)
                        .path("events");
        for (var event : events)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, id, events);
        return events;
    }

    public JsonNode evidence(WorkspacePrincipal principal, String id) throws Exception {
        var link = session(principal, id);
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
        var raw =
                official.runtimeRequest(
                        principal,
                        "GET",
                        "/api/sessions/"
                                + link.path("officialRuntimeSessionId").asText()
                                + "/events?after=0",
                        null);
        for (var event : raw)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, id, raw);
        result.set("runtimeEvents", raw);
        if (observations != null) observations.observe(principal, link, raw);
        return result;
    }

    public java.io.InputStream stream(WorkspacePrincipal principal, String id, String after)
            throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        return official.stream(
                principal,
                "/api/v1/sessions/"
                        + officialId(session(principal, id))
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
        return dispatch(principal, principal, id, key, text, files, python);
    }

    public JsonNode sendGranted(WorkspacePrincipal owner, WorkspacePrincipal consumer,
            String id, String key, String text) throws Exception {
        return sendGranted(owner, consumer, id, key, text, null);
    }

    public JsonNode sendGranted(WorkspacePrincipal owner, WorkspacePrincipal consumer,
            String id, String key, String text, ArrayNode files) throws Exception {
        requireGrantedScope(owner, consumer);
        return dispatch(owner, consumer, id, key, text, files, null);
    }

    private JsonNode dispatch(WorkspacePrincipal owner, WorkspacePrincipal principal,
            String id, String key, String text, ArrayNode files, PythonAnalysis.Turn python) throws Exception {
        requireKey(key);
        if (text == null || text.isBlank() || text.length() > 32768 || text.contains(KnowledgeTurns.PREFIX))
            throw new ConfigurationStore.Failure(400, "INVALID_MESSAGE");
        var link = session(principal, id);
        String officialSession = officialId(link);
        if (python != null && !pythonSession(principal, id, link.get("agentId").asText(),
                link.get("configurationRevision").asLong()))
            throw Jdbc.fail(403, "PYTHON_DEBUG_SESSION_REQUIRED");
        if (files != null && (!scopedSessions() || sessionFiles == null))
            throw Jdbc.fail(409, "SESSION_FILES_DISABLED");
        String payloadHash = files == null ? ConfigurationStore.hash(text)
                : ConfigurationStore.hash("session-files/v1/" + ConfigurationStore.JSON.writeValueAsString(List.of(text, files)));
        String hash = python == null ? payloadHash : python.requestHash(payloadHash);
        try (var con = db.connection()) {
            Jdbc.update(
                    con,
                    "INSERT INTO studio_agent_delivery_view"
                        + " (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)"
                        + " VALUES (?,?,?,?,?,?,?,NULL)",
                    principal.tenantId(),
                    principal.workspaceId(),
                    principal.userId(),
                    id,
                    key,
                    hash,
                    "dispatching");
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
                    try (var claim =
                            connection.prepareStatement(
                                    "UPDATE studio_agent_delivery_view SET delivery_status='dispatching'"
                                        + " WHERE tenant_id=? AND workspace_id=? AND user_id=? AND"
                                        + " session_id=? AND request_key=? AND"
                                        + " delivery_status='not_dispatched'")) {
                        bind(claim, principal);
                        claim.setString(4, id);
                        claim.setString(5, key);
                        if (claim.executeUpdate() != 1)
                            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
                    }
                }
            }
        }
        long before = 0;
        ObjectNode metadata = ConfigurationStore.JSON.createObjectNode();
        var turn = ConfigurationStore.JSON.createObjectNode();
        ApplicationRuntime runtime;
        try {
            runtime = ApplicationRuntime.byEngine(link.path("engine").textValue());
            runtime.requireAvailable(official);
            if (python != null) python.requireCurrent(owner, db);
            for (var event : runtimeEvents(principal, id, "0"))
                before = Math.max(before, event.path("seq").asLong());
            turn.put("message", knowledge.prepare(owner, principal, link, key, text, metadata));
            if (files != null) {
                String runId = UUID.nameUUIDFromBytes(("studio-files/" + id + "/" + key + "/" + hash)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                turn.putObject("fileContext").put("runId", runId)
                        .set("attachments", sessionFiles.begin(principal, officialSession, runId, files));
            }
            if (python != null) python.bind(link, key, turn, metadata);
        } catch (Exception e) {
            try (var connection = db.connection();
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
                    && (files != null || python != null || failure.getMessage().startsWith("KNOWLEDGE_")
                            || failure.getMessage().startsWith("AGENT_RUNTIME_"))) throw failure;
            throw new ConfigurationStore.Failure(503, "OFFICIAL_EVIDENCE_UNAVAILABLE");
        }
        metadata.put("requestKey", key)
                        .put("beforeSequence", Long.toString(before))
                        .put("submittedAt", Instant.now().toString());
        {
            String serialized =
                    ConfigurationStore.JSON.writeValueAsString(Map.of("studio", metadata));
            db.tx(
                    tx -> {
                        if (Jdbc.update(
                                        tx,
                                        "UPDATE studio_agent_delivery_view SET receipt_json=? WHERE"
                                            + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                            + " session_id=? AND request_key=?",
                                        Jdbc.document(tx, serialized),
                                        principal.tenantId(),
                                        principal.workspaceId(),
                                        principal.userId(),
                                        id,
                                        key)
                                != 1)
                            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
                        return null;
                    });
        }
        JsonNode receipt;
        try {
            receipt =
                    official.request(
                            principal,
                            "POST",
                            "/api/v1/chats/" + link.path("officialChatId").asText() + "/turns",
                            turn);
        } catch (Exception e) {
            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
        }
        if (!runtime.matchesTurn(receipt, official.mode(), link.path("officialChatId").asText(),
                        officialSession, link.path("officialRuntimeSessionId").asText())
                || files != null && !turn.at("/fileContext/runId").equals(receipt.get("runId"))
                || python != null && !turn.at("/scriptContext/grantId").equals(receipt.get("runId")))
            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
        if (receipt instanceof ObjectNode object) object.set("studio", metadata);
        {
            db.tx(
                    tx -> {
                        if (metadata.has("knowledgeTurn") && receipt instanceof ObjectNode object) {
                            var current = KnowledgeTurns.delivery(tx, principal, id, key,
                                    metadata.path("knowledgeTurn").asText());
                            object.set("studio", current.get("studio"));
                        }
                        String serialized = ConfigurationStore.JSON.writeValueAsString(receipt);
                        if (Jdbc.update(
                                        tx,
                                        "UPDATE studio_agent_delivery_view SET"
                                            + " delivery_status='acknowledged',receipt_json=? WHERE"
                                            + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                            + " session_id=? AND request_key=?",
                                        Jdbc.document(tx, serialized),
                                        principal.tenantId(),
                                        principal.workspaceId(),
                                        principal.userId(),
                                        id,
                                        key)
                                != 1)
                            throw new ConfigurationStore.Failure(409, "DELIVERY_RESULT_UNKNOWN");
                        return null;
                    });
        }
        return KnowledgeTurns.publicReceipt(receipt);
    }

    public JsonNode cancel(WorkspacePrincipal principal, String id, String runId) throws Exception {
        if (runId == null || !runId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new ConfigurationStore.Failure(400, "RUN_ID_REQUIRED");
        var link = session(principal, id);
        officialId(link);
        // This records delivery of one cancellation intent, not a second Run state machine.
        // An absent ACK cannot justify posting the interrupt again, even after process restart.
        String key = "cancel:" + ConfigurationStore.hash(runId).substring(0, 56),
                hash = ConfigurationStore.hash("user.interrupt:" + runId);
        return dispatchOnce(principal, id, key, hash, "CANCEL_RESULT_UNKNOWN",
                () -> official.runtimeRequest(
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
        String runtimeId = officialId(link);
        if (analysis == null || !pythonSession(principal,id,link.get("agentId").asText(),
                link.get("configurationRevision").asLong()))
            throw Jdbc.fail(404, "PYTHON_PREVIEW_UNAVAILABLE");
        var ticket = ToolConfirmations.current(link, runtimeEvents(principal,id,"0"),runId,confirmationId);
        if (!"studio_python".equals(ticket.get("toolName").textValue()))
            throw Jdbc.fail(404, "PYTHON_PREVIEW_UNAVAILABLE");
        var response = official.runtimeRequest(principal,"GET",
                "/api/sessions/" + runtimeId + "/python-approvals/" + confirmationId + "?runId=" + runId, null);
        return ToolConfirmations.checkedPreview(ticket,response);
    }

    public JsonNode decide(WorkspacePrincipal principal, String id, String runId,
            String confirmationId, JsonNode body) throws Exception {
        if (!ToolConfirmations.DECISION.valid(body))
            throw new ConfigurationStore.Failure(400, "INVALID_TOOL_DECISION");
        var link = session(principal, id);
        officialId(link);
        boolean approve = "approve".equals(body.path("decision").asText());
        String key = "decision:" + confirmationId;
        String hash = ConfigurationStore.hash("tool:" + runId + ":" + confirmationId + ":" + approve);
        var prior = previous(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN");
        if (prior != null) return prior;
        var ticket = ToolConfirmations.current(link, runtimeEvents(principal, id, "0"), runId, confirmationId);
        return dispatchOnce(principal, id, key, hash, "TOOL_DECISION_RESULT_UNKNOWN", () -> {
            boolean script = "studio_python".equals(ticket.path("toolName").asText());
            if (script) {
                if (!scopedSessions() || analysis == null) throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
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
            var receipt = ToolConfirmations.receipt(official.runtimeRequest(principal, "POST",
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

    /** Claim before I/O, release the connection during I/O, and never repeat an uncertain delivery. */
    private JsonNode dispatchOnce(WorkspacePrincipal principal, String id, String key, String hash,
            String unknown, java.util.concurrent.Callable<JsonNode> dispatch) throws Exception {
        try (var con = db.connection()) {
            Jdbc.update(
                    con,
                    "INSERT INTO studio_agent_delivery_view"
                        + " (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)"
                        + " VALUES (?,?,?,?,?,?,?,NULL)",
                    principal.tenantId(),
                    principal.workspaceId(),
                    principal.userId(),
                    id,
                    key,
                    hash,
                    "dispatching");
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
        String sessionId = officialId(session(principal, id));
        var result = official.request(principal, "DELETE", "/api/v1/sessions/" + sessionId, null);
        if (!"closed".equals(result.path("status").asText()))
            throw new ConfigurationStore.Failure(502, "SANDBOX_CLEANUP_UNCONFIRMED");
        return ConfigurationStore.JSON.createObjectNode().put("status", "closed");
    }

    private String officialId(JsonNode session) {
        if (session.path("officialSessionId").isNull())
            throw new ConfigurationStore.Failure(409, "SESSION_PROVISIONING_RESULT_UNKNOWN");
        String id = session.path("officialSessionId").asText();
        if (!official.mode().matches(id, session.path("officialRuntimeSessionId").textValue()))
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
