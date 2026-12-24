package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.PythonAnalysis;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.validation.RequestFields;

import java.util.Objects;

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

    public record Submission(String sessionId, JsonNode receipt) {}

    record RuntimePage(JsonNode events, JsonNode preview, boolean replyAllowed) {}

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

    private enum Observation {
        NONE, METADATA, DEBUG;

        static Observation forOrigin(boolean debug) {
            return debug ? DEBUG : METADATA;
        }
    }

    private final Jdbc db;
    private final ConfigurationStore configurations;
    private final DefinitionCompiler compiler;
    private final OfficialServiceClient official;
    private final ExecutionRouting routing;
    private final RuntimeRegistrar registrar;
    private final ExecutionSessions sessions;
    private final ExecutionTurnDelivery delivery;
    final KnowledgeTurns knowledge;
    private OfficialRunExport observations;
    DebugRunAssociations debugRuns;
    volatile DebugSessionHistory sessionHistory;
    private WorkbenchDispatch workbench;
    private SessionFiles sessionFiles;
    private PythonAnalysis analysis;
    private NativeToolTurns nativeTools;

    public ExecutionLinks(
            DataSource db,
            ConfigurationStore configurations,
            DefinitionCompiler compiler,
            OfficialServiceClient official) {
        this(new Jdbc(db, configurations.schema()), configurations, compiler, official);
    }

    public ExecutionLinks(
            Jdbc db,
            ConfigurationStore configurations,
            DefinitionCompiler compiler,
            OfficialServiceClient official) {
        this.db = Objects.requireNonNull(db);
        this.configurations = configurations;
        this.knowledge = new KnowledgeTurns(this.db, configurations);
        this.compiler = compiler;
        this.official = official;
        this.routing = new ExecutionRouting(official);
        this.registrar = new RuntimeRegistrar(this.db, configurations, compiler, official, routing);
        this.sessions = new ExecutionSessions(this.db, configurations, official, routing, registrar);
        this.delivery =
                new ExecutionTurnDelivery(
                        this, this.db, configurations, compiler, official, routing, knowledge, registrar, sessions);
    }

    WorkbenchDispatch workbench() { return workbench; }
    PythonAnalysis analysis() { return analysis; }
    NativeToolTurns nativeTools() { return nativeTools; }

    public void workbenchDispatch(WorkbenchDispatch dispatcher) {
        this.workbench = Objects.requireNonNull(dispatcher);
    }

    public boolean deferred(String preference) {
        return workbench != null && scopedSessions() && WorkbenchDispatch.PREFERENCE.equalsIgnoreCase(preference);
    }

    /** The primary gateway owns the policy, independently of any particular session or engine. */
    public JsonNode agentGatewayPolicy(WorkspacePrincipal owner) {
        if (official == null) throw Jdbc.fail(503, "AGENT_GATEWAY_UNAVAILABLE");
        return official.agentGatewayPolicy(owner);
    }

    public JsonNode contextCompaction(WorkspacePrincipal owner, JsonNode update) {
        if (official == null) throw Jdbc.fail(503, "HOOK_RUNTIME_UNAVAILABLE");
        return official.contextCompaction(owner, update);
    }

    /** Read only the configured service's catalogue. Never send a probe turn or a script. */
    public SandboxStatus sandboxStatus() throws InterruptedException {
        if (official == null) return null;
        if (!official.scoped()) return new SandboxStatus(SessionMode.OFF.setting, true, false);
        try {
            return SandboxStatus.from(official.request("GET", "/api/v1/runtimes", null), official.mode());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception unavailable) {
            return null;
        }
    }

    public JsonNode submissionStatus(
            WorkspacePrincipal owner, String id, String key, String deployment, boolean checkStart)
            throws Exception {
        if (workbench == null) throw Jdbc.fail(404, "SESSION_NOT_FOUND");
        var result = workbench.status(owner, id, key, deployment);
        if (!checkStart || !result.path("accepted").asBoolean() || !result.path("receipt").hasNonNull("inputEventId"))
            return result;
        var link = session(owner, id);
        if (!"managed".equals(link.path("runner").textValue())) return result;
        try {
            var events = runtimePage(owner, link, "0", false, Observation.NONE).events();
            if (ManagedStartFailure.matches(link.path("officialRuntimeSessionId").textValue(),
                    result.path("receipt"), events)) {
                var saved = configurations.get(owner, link.path("agentId").asText(),
                        link.path("configurationRevision").asLong());
                String version = saved.at("/definition/presentation/versionId").textValue();
                if (LegacyExecutionProjection.uuid(version))
                    result.put("applicationVersionId", version).put("state", "failed_before_start");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // A failed read cannot disprove a durable admission or prove a failed start.
        }
        return result;
    }

    public void debugRuns(DebugRunAssociations index) {
        this.debugRuns = Objects.requireNonNull(index);
    }

    public ExecutionLinks nativeAgentScope(OfficialServiceClient client) {
        routing.configure(client);
        return this;
    }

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
        sessions.officialId(link);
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
        if (!analysis.enabled(owner, saved)) return false;
        var catalog = official.request("GET", "/api/v1/runtimes", null);
        return ApplicationRuntime.from(saved.path("definition"), official.mode()).available(catalog, official.mode())
                && catalog.path("pythonAnalysis").booleanValue();
    }

    public PythonAnalysis.Turn pythonTurn(WorkspacePrincipal owner, JsonNode saved, JsonNode mode)
            throws Exception {
        if (mode == null) return null;
        if (!scopedSessions() || analysis == null)
            throw Jdbc.fail(403, "PYTHON_NOT_AUTHORIZED");
        return analysis.permit(owner, saved, mode, false);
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

    public boolean isolatedSessions() { return official != null && official.isolated(); }

    public boolean scopedSessions() { return official != null && official.scoped(); }

    public ExecutionLinks memoryProjection(OfficialMemoryProjection projection) {
        registrar.memoryProjection(projection);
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
        compiler.requireModelConnections(principal, saved);
        var selected = routing.select(saved.path("definition"));
        ApplicationRuntime.from(saved.path("definition"), selected.mode()).requireAvailable(selected);
        compiler.compile(principal, saved, selected.mode());
    }

    public void checkAttachments(JsonNode saved, ArrayNode files) {
        if (files != null && !files.isEmpty() && (!scopedSessions() || sessionFiles == null))
            throw Jdbc.fail(409, "SESSION_FILES_DISABLED");
    }

    public SessionFiles publishedSessionFiles(JsonNode fixed) {
        return scopedSessions() ? sessionFiles : null;
    }

    public void checkPublishedAttachments(JsonNode fixed, ArrayNode files) {
        checkAttachments(fixed, files);
    }

    public JsonNode runtimeEvents(WorkspacePrincipal principal, String id, String after) throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var snapshot = sessionSnapshot(principal, id);
        return runtimePage(principal, snapshot.link(), after, false, Observation.forOrigin(snapshot.debug())).events();
    }

    JsonNode readRuntimeEventsUnobserved(WorkspacePrincipal principal, JsonNode link) throws Exception {
        return runtimePage(principal, link, "0", false, Observation.NONE).events();
    }

    JsonNode projectionEvents(WorkspacePrincipal principal, JsonNode link) throws Exception {
        boolean debug = false;
        if (observations != null && observations.turnsEnabled()) {
            try {
                debug = debugSession(principal, link.path("id").asText());
            } catch (Exception unavailable) {
                // Missing proof must suppress content without breaking the read or the trace.
            }
        }
        return runtimePage(principal, link, "0", false, Observation.forOrigin(debug)).events();
    }

    JsonNode historyEvents(WorkspacePrincipal principal, String id) throws Exception {
        return runtimePage(principal, session(principal, id), "0", false, Observation.NONE).events();
    }

    RuntimePage projectionPage(WorkspacePrincipal principal, JsonNode link, boolean workbench) throws Exception {
        return projectionPage(principal, link, workbench, debugSession(principal, link.get("id").asText()));
    }

    RuntimePage projectionPage(WorkspacePrincipal principal, SessionSnapshot snapshot, boolean workbench)
            throws Exception {
        return projectionPage(principal, snapshot.link(), workbench, snapshot.debug());
    }

    private RuntimePage projectionPage(
            WorkspacePrincipal principal, JsonNode link, boolean workbench, boolean debug)
            throws Exception {
        boolean nativeRoute = "managed".equals(link.path("runner").textValue())
                && isAgentScopeEngine(link.path("engine").textValue());
        String sessionId = link.get("id").asText();
        boolean replyAllowed = (nativeRoute || routing.forSession(link).scoped())
                && (debug || workbench && plazaSession(principal, sessionId));
        return runtimePage(principal, link, "0", replyAllowed, Observation.forOrigin(debug));
    }

    RuntimePage liveTail(WorkspacePrincipal owner, SessionSnapshot snapshot, long cursor) throws Exception {
        var link = snapshot.link();
        boolean managed = "managed".equals(link.path("runner").textValue())
                && isAgentScopeEngine(link.path("engine").textValue());
        if (cursor < 2 || !(managed || routing.forSession(link).scoped())
                || !(snapshot.debug() || plazaSession(owner, link.get("id").asText()))) return null;
        return runtimePage(owner, link, Long.toString(cursor - 1), true, Observation.NONE);
    }

    private RuntimePage runtimePage(
            WorkspacePrincipal principal, JsonNode link, String after, boolean replyAllowed, Observation observe)
            throws Exception {
        var selected = routing.forSession(link);
        sessions.officialId(link);
        String runtimeId = link.path("officialRuntimeSessionId").asText();
        var page = selected.runtimeHistory(principal, runtimeId, after, replyAllowed);
        boolean envelope = replyAllowed && !selected.scoped() && page.isObject();
        var raw = envelope ? page.path("events") : page;
        if (!raw.isArray()) throw Jdbc.fail(502, "OFFICIAL_EVIDENCE_UNAVAILABLE");
        for (var event : raw)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, link.get("id").asText(), raw);
        if (observe != Observation.NONE && "0".equals(after)) {
            if (sessionHistory != null) sessionHistory.observe(principal, link, raw);
            if (observations != null) observeRuntime(principal, link, selected, raw, observe == Observation.DEBUG);
        }
        return new RuntimePage(raw, envelope ? page.get("replyPreview") : null, replyAllowed);
    }

    private void observeRuntime(
            WorkspacePrincipal principal, JsonNode link, OfficialServiceClient selected, JsonNode raw, boolean debug) {
        if (selected.mode().scoped())
            observations.observeGateway(principal, link, raw, debug,
                    after -> selected.controlHistory(principal, link.path("officialSessionId").asText(), after));
        else observations.observe(principal, link, raw, debug);
    }

    public JsonNode prepareConfiguration(WorkspacePrincipal principal, JsonNode supplied) throws Exception {
        return registrar.prepareConfigurationFor(principal, principal, supplied, nativeTools != null);
    }

    public JsonNode prepareGrantedConfiguration(
            WorkspacePrincipal resourcePrincipal, WorkspacePrincipal runtimePrincipal, JsonNode supplied)
            throws Exception {
        sessions.requireGrantedScope(resourcePrincipal, runtimePrincipal);
        return registrar.prepareConfigurationFor(resourcePrincipal, runtimePrincipal, supplied, nativeTools != null);
    }

    JsonNode registerBuilder(WorkspacePrincipal principal, JsonNode saved) throws Exception {
        return registrar.registerBuilder(principal, saved, nativeTools != null);
    }

    public void preloadSaved(WorkspacePrincipal owner, JsonNode saved) {
        registrar.preloadSaved(owner, saved, nativeTools != null);
    }

    public JsonNode createSession(WorkspacePrincipal principal, String agentId, long revision, String key)
            throws Exception {
        return sessions.createSessionFor(principal, principal, agentId, revision, key, null, false, null,
                nativeTools != null);
    }

    public JsonNode createPlazaSession(
            WorkspacePrincipal principal, String agentId, long revision, String key, String releaseId)
            throws Exception {
        return sessions.createSessionFor(principal, principal, agentId, revision, key, null, false,
                RequestFields.uuid(releaseId), nativeTools != null);
    }

    public boolean plazaSession(WorkspacePrincipal principal, String sessionId) throws Exception {
        return db.read(c -> DebugSessionHistory.activePlaza(c, principal, sessionId));
    }

    public String plazaRelease(WorkspacePrincipal principal, String sessionId) throws Exception {
        return db.read(c -> DebugSessionHistory.plazaRelease(c, principal, sessionId));
    }

    public JsonNode createDebugSession(
            WorkspacePrincipal principal, String agentId, long revision, String key, PythonAnalysis.Turn python)
            throws Exception {
        return sessions.createSessionFor(principal, principal, agentId, revision, key, python, true, null,
                nativeTools != null);
    }

    public boolean debugSession(WorkspacePrincipal principal, String sessionId) throws Exception {
        return db.read(c -> DebugSessionHistory.isDebug(c, principal, sessionId));
    }

    public boolean pythonSession(WorkspacePrincipal principal, String sessionId, String agentId, long revision)
            throws Exception {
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

    public JsonNode createGrantedSession(
            WorkspacePrincipal resourcePrincipal,
            WorkspacePrincipal runtimePrincipal,
            String agentId,
            long revision,
            String key)
            throws Exception {
        sessions.requireGrantedScope(resourcePrincipal, runtimePrincipal);
        return sessions.createSessionFor(resourcePrincipal, runtimePrincipal, agentId, revision, key, null, false,
                null, nativeTools != null);
    }

    public JsonNode session(WorkspacePrincipal principal, String id) throws Exception {
        return sessionSnapshot(principal, id).link();
    }

    SessionSnapshot sessionSnapshot(WorkspacePrincipal principal, String id) throws Exception {
        return sessions.sessionSnapshot(principal, id, false);
    }

    public JsonNode events(WorkspacePrincipal principal, String id, String after) throws Exception {
        if (after != null && !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var snapshot = sessionSnapshot(principal, id);
        var link = snapshot.link();
        var selected = routing.forSession(link);
        String officialId = sessions.officialId(link);
        var events = selected.controlHistory(principal, officialId, after == null ? "0" : after);
        for (var event : events)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, id, events);
        if (observations != null && selected.mode().scoped() && (after == null || "0".equals(after)))
            observations.observe(principal, link, events, snapshot.debug());
        return events;
    }

    public JsonNode evidence(WorkspacePrincipal principal, String id) throws Exception {
        var snapshot = sessionSnapshot(principal, id);
        var link = snapshot.link();
        var selected = routing.forSession(link);
        sessions.officialId(link);
        var result = ConfigurationStore.JSON.createObjectNode();
        result.set("session", link);
        result.set("configuration", configurations.get(principal, link.path("agentId").asText(),
                Long.parseLong(link.path("configurationRevision").asText())));
        result.set("officialEvents", events(principal, id, "0"));
        var raw = selected.runtimeHistory(principal, link.path("officialRuntimeSessionId").asText(), "0");
        for (var event : raw)
            if (event instanceof ObjectNode object && object.has("seq"))
                object.put("seq", event.path("seq").asText());
        knowledge.project(principal, id, raw);
        result.set("runtimeEvents", raw);
        if (observations != null && !selected.mode().scoped())
            observations.observe(principal, link, raw, snapshot.debug());
        return result;
    }

    public java.io.InputStream stream(WorkspacePrincipal principal, String id, String after) throws Exception {
        if (after == null || !after.matches("[0-9]{1,18}"))
            throw new ConfigurationStore.Failure(400, "INVALID_CURSOR");
        var link = session(principal, id);
        return routing.forSession(link).stream(
                principal, "/api/v1/sessions/" + sessions.officialId(link) + "/events/stream?after=" + after);
    }

    public JsonNode send(WorkspacePrincipal principal, String id, String key, String text) throws Exception {
        return send(principal, id, key, text, null);
    }

    public JsonNode send(WorkspacePrincipal principal, String id, String key, String text, ArrayNode files)
            throws Exception {
        return send(principal, id, key, text, files, null);
    }

    public JsonNode send(
            WorkspacePrincipal principal, String id, String key, String text, ArrayNode files, PythonAnalysis.Turn python)
            throws Exception {
        return delivery.dispatch(principal, principal, id, key, text, files, python, false);
    }

    public JsonNode sendWorkbench(
            WorkspacePrincipal principal, String id, String key, String text, ArrayNode files, PythonAnalysis.Turn python)
            throws Exception {
        return delivery.dispatch(principal, principal, id, key, text, files, python, true);
    }

    public JsonNode sendGranted(
            WorkspacePrincipal owner, WorkspacePrincipal consumer, String id, String key, String text)
            throws Exception {
        return sendGranted(owner, consumer, id, key, text, null);
    }

    public JsonNode sendGranted(
            WorkspacePrincipal owner, WorkspacePrincipal consumer, String id, String key, String text, ArrayNode files)
            throws Exception {
        return sendGranted(owner, consumer, id, key, text, files, null);
    }

    public JsonNode sendGranted(
            WorkspacePrincipal owner, WorkspacePrincipal consumer, String id, String key, String text,
            ArrayNode files, WorkspacePrincipal verifiedMember) throws Exception {
        sessions.requireGrantedScope(owner, consumer);
        return delivery.dispatch(owner, consumer, id, key, text, files, null, false,
                null, null, null, verifiedMember);
    }

    public Submission submitWorkbench(
            ConfigurationStore.Revision revision,
            String sessionId,
            String release,
            String sessionKey,
            String turnKey,
            String text,
            ArrayNode files,
            PythonAnalysis.Turn python,
            boolean async)
            throws Exception {
        var principal = revision.owner();
        var saved = revision.saved();
        boolean debug = release == null;
        if (!debug) RequestFields.uuid(release);
        SessionSnapshot snapshot = sessionId == null
                ? sessions.openSession(principal, principal, saved, sessionKey, python, debug, release,
                        debug ? null : revision.registration(), nativeTools != null)
                : sessions.resume(principal, sessionId, saved, release, nativeTools != null);
        JdbcTiming.mark(sessionId == null ? TurnPhase.CREATE : TurnPhase.RESUME);
        String id = snapshot.link().get("id").asText();
        var receipt = delivery.dispatch(principal, principal, id, turnKey, text, files, python, async, snapshot,
                saved, null, principal);
        return new Submission(id, receipt);
    }

    public JsonNode followPublished(WorkspacePrincipal principal, String sessionId, JsonNode saved) throws Exception {
        return sessions.followPublished(principal, sessionId, saved, nativeTools != null);
    }

    public ObjectNode startWorkbench(
            ConfigurationStore.Revision revision,
            String existing,
            String release,
            String sessionKey,
            String turnKey,
            String clientKey,
            String text,
            ArrayNode files,
            PythonAnalysis.Turn python)
            throws Exception {
        return delivery.startWorkbench(revision, existing, release, sessionKey, turnKey, clientKey, text, files,
                python);
    }

    public JsonNode cancel(WorkspacePrincipal principal, String id, String runId) throws Exception {
        return delivery.cancel(principal, id, runId);
    }

    public JsonNode previewPython(WorkspacePrincipal principal, String id, String runId, String confirmationId)
            throws Exception {
        return delivery.previewPython(principal, id, runId, confirmationId);
    }

    public JsonNode decide(
            WorkspacePrincipal principal, String id, String runId, String confirmationId, JsonNode body)
            throws Exception {
        return delivery.decide(principal, id, runId, confirmationId, body);
    }

    public JsonNode closeSandbox(WorkspacePrincipal principal, String id) throws Exception {
        return sessions.closeSandbox(principal, id);
    }
}
