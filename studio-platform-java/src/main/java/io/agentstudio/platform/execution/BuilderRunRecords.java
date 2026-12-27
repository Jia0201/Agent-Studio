package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.resources.SessionFiles;

import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** One command owns both its ephemeral progress and the ordered records in its final receipt. */
public final class BuilderRunRecords {
    private static final String LOAD_SKILL = "load_skill_through_path";
    private final ArrayNode records = JSON.createArrayNode();
    private final Set<String> observedTools = new LinkedHashSet<>();
    private final Consumer<JsonNode> progress;
    private final BuilderAgentSteps agentSteps;
    private final boolean homeBuilder;
    private Consumer<String> skillPreview;
    private boolean modelObserved;
    private boolean complete;
    private boolean sandbox;
    private String environment = "agentscope";
    private boolean closed;
    private String builderId;
    private String skillRequest;
    private String fileRun;
    private UnaryOperator<JsonNode> verifySkillOutputs;
    private TextExports exports;
    private record TextExports(String key, SessionFiles storage, WorkspacePrincipal owner,
                               String session, String run) {}
    private ArrayNode pendingFiles;
    private ArrayNode inputs;
    private JsonNode outputs;
    private boolean builtinSkillRead;
    private ObjectNode draftContext;
    private ObjectNode binding;
    private String conversationId;
    private Runnable discardFresh;
    private java.util.function.BiConsumer<String, String> observation;

    void capture(java.util.function.BiConsumer<String, String> publish) {
        observation = publish;
    }

    public void committed(ObjectNode session) {
        discardFresh = null;
        if (observation == null) return;
        var turns = session.path("turns");
        observation.accept(session.path("id").asText(), turns.get(turns.size() - 1).path("reply").asText());
    }

    JsonNode binding() { return binding; }
    boolean retainsSession() { return homeBuilder || conversationId != null; }

    /** A business UUID selects the server-owned receipt. Never accept a runtime ID from a client. */
    public BuilderRunRecords conversation(String id) {
        if (homeBuilder || conversationId != null || sandbox) throw new IllegalStateException();
        if (id != null) conversationId = io.agentstudio.platform.validation.RequestFields.uuid(id);
        return this;
    }

    String conversationId() { return conversationId; }

    void resume(ObjectNode saved) {
        if (conversationId == null || binding != null) throw new IllegalStateException();
        binding = saved;
    }

    void retained(JsonNode chat, Runnable discard) {
        if (!retainsSession() || !sandbox || !complete || closed) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        binding = ((ObjectNode) chat).deepCopy().retain("id", "tenant", "namespace", "agentId", "runtime",
                "sessionId", "runtimeSessionId", "engine", "runner", "isolation");
        discardFresh = discard;
        add(step("session_retained", Instant.now()));
    }

    public void bind(ObjectNode session) {
        if (binding == null || !complete) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        session.set("runtimeBinding", binding);
    }

    public void discardUncommitted() {
        if (discardFresh != null) discardFresh.run();
    }

    /** A fresh, private handoff for this command only. Never add the draft to progress records. */
    public void resumeDraft(JsonNode session) {
        if (!homeBuilder || draftContext != null) throw new IllegalStateException();
        draftContext = BuilderDraftContext.from(session);
        if (session.has("runtimeBinding")) binding = (ObjectNode) session.required("runtimeBinding");
    }

    void attachDraft(ObjectNode turn, String agentId) {
        if (draftContext != null) {
            turn.put("expectedAgentId", agentId).set("builderContext", draftContext);
            draftContext = null;
        }
    }

    /** Only for builders with pinned skills. This grants no session file access. */
    void allowBuiltinSkillRead() {
        builtinSkillRead = true;
    }

    public void files(String id, ArrayNode files) {
        if (fileAccess()) throw fail(409, "FILE_SESSION_FORBIDDEN");
        builderId = id;
        pendingFiles = files;
    }

    public void skillFiles(String requestKey) {
        if (fileAccess() || requestKey == null) throw fail(409, "FILE_SESSION_FORBIDDEN");
        skillRequest = requestKey;
    }

    /** A successful, verified Skill run can export validated texts without granting guest tools. */
    public void skillExports(String key, SessionFiles storage, WorkspacePrincipal owner, BuilderRuntime.Result result) {
        if (fileAccess() || exports != null || outputs != null || !sandbox
                || (!closed && binding == null) || !complete || key == null)
            throw fail(409, "FILE_SESSION_FORBIDDEN");
        exports = new TextExports(key, storage, owner, result.sessionId(), result.runId());
    }

    public boolean canExport() { return exports != null; }

    public void export(String key, ArrayNode files) throws Exception {
        if (exports == null || !exports.key.equals(key) || files.isEmpty() || outputs != null || fileAccess())
            throw fail(409, "FILE_SESSION_FORBIDDEN");
        var target = exports;
        var storage = target.storage;
        storage.beginSkillBuilder(target.owner, target.session, key, target.run);
        var saved = storage.save(target.owner, target.session, target.run, java.util.UUID.randomUUID().toString(), files);
        outputs = storage.skillOutputs(target.owner, target.session, target.run, saved);
        fileRun = target.run;
        add(step("exported", Instant.now()));
    }

    boolean fileAccess() { return builderId != null || skillRequest != null; }

    void prepareFiles(ExecutionLinks links, io.agentstudio.platform.context.WorkspacePrincipal owner,
            String session, ObjectNode turn) throws Exception {
        if (!fileAccess()) return;
        if (!sandbox || links.sessionFiles() == null) throw fail(409, "SESSION_FILES_DISABLED");
        if (inputs != null) throw fail(409, "FILE_SESSION_FORBIDDEN");
        String run = java.util.UUID.randomUUID().toString();
        var storage = links.sessionFiles();
        if (skillRequest != null) {
            inputs = storage.beginSkillBuilder(owner, session, skillRequest, run);
            fileRun = run;
            verifySkillOutputs = files -> storage.skillOutputs(owner, session, run, files);
        } else inputs = storage.beginBuilder(owner, session, builderId, run, pendingFiles);
        pendingFiles = null;
        turn.putObject("fileContext").put("runId", run).set("attachments", inputs);
    }

    public BuilderRunRecords(Consumer<JsonNode> progress) {
        this(progress, null);
    }

    public static BuilderRunRecords forAgent(Consumer<JsonNode> progress) {
        return new BuilderRunRecords(progress, BuiltinAgent.AGENT);
    }

    BuilderDraftProgress draftProgress() {
        return homeBuilder && progress != null ? new BuilderDraftProgress(progress) : null;
    }

    public static BuilderRunRecords forCard(Consumer<JsonNode> progress) {
        return new BuilderRunRecords(progress, BuiltinAgent.CARD);
    }

    public static BuilderRunRecords forSkill(Consumer<JsonNode> progress) {
        return new BuilderRunRecords(progress, BuiltinAgent.SKILL);
    }

    private BuilderRunRecords(Consumer<JsonNode> progress, BuiltinAgent builder) {
        this.progress = progress;
        this.agentSteps = builder == null ? null : new BuilderAgentSteps(progress);
        // Skill receipts also require one summary record per tool for evidence validation.
        this.homeBuilder = builder == BuiltinAgent.AGENT;
    }

    /** In-memory input to the Skill proposal parser, never a record or a browser frame. */
    public void skillPreview(Consumer<String> sink) {
        skillPreview = sink;
    }

    Consumer<String> skillPreview() {
        return skillPreview;
    }

    private static ObjectNode step(String name, Instant at) {
        return JSON.createObjectNode().put("step", name).put("at", at.toString());
    }

    private void add(ObjectNode record) {
        records.add(record);
        if (progress != null) progress.accept(record.deepCopy());
    }

    public void accepted(long startedAt) {
        add(step("accepted", Instant.ofEpochMilli(startedAt)));
    }

    public void context(int materials, int files) {
        add(step("context", Instant.now()).put("materials", materials).put("files", files));
    }

    void runtime() {
        add(step("runtime", Instant.now()));
    }

    void scopedRuntime(boolean isolated) {
        sandbox = true;
        environment = isolated ? "sandbox" : "execution";
        add(step("runtime", Instant.now()).put("environment", environment).put("runner", "harness"));
    }

    void sandboxClosed() {
        if (!sandbox || !complete || closed) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        closed = true;
        add(step("sandbox_closed", Instant.now()));
    }

    void submitted() {
        add(step("submitted", Instant.now()));
    }

    /** Each event extends the turn snapshot. Never expose event payloads or count a child's model call. */
    void observe(String sessionId, String runId, JsonNode events) {
        if (fileRun != null && !fileRun.equals(runId)) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        var skillCalls = new HashSet<String>();
        for (var event : LegacyExecutionProjection.forRun(events, runId)) {
            if (event.has("sessionId") && !sessionId.equals(event.path("sessionId").textValue()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            String type = LegacyExecutionProjection.type(event);
            // Building a draft never conveys the draft's business tool permissions.
            if (type.equals("agent.tool_use") || type.equals("agent.tool_result")
                    || type.equals("tool.call") || type.equals("tool.result")) {
                if (!LegacyExecutionProjection.root(event))
                    throw fail(502, "BUILDER_UNEXPECTED_TOOL_ACTIVITY");
                if (builtinSkillRead && observeSkillRead(event, type, sessionId, runId, skillCalls)) {
                    if (agentSteps != null) agentSteps.tool(event, type, LOAD_SKILL);
                    continue;
                }
                String name = event.at("/payload/toolName").asText();
                boolean directory = homeBuilder && Set.of("studio_list_skills", "studio_list_mcp",
                        "studio_list_prompts", "studio_list_models").contains(name);
                if (!sandbox || !(directory || fileAccess() && Set.of("studio_read_text", "studio_write_text").contains(name)))
                    throw fail(502, "BUILDER_UNEXPECTED_TOOL_ACTIVITY");
                if (agentSteps != null && BuilderAgentSteps.belongsToRoot(event, sessionId, runId))
                    agentSteps.tool(event, type, name);
                if (observedTools.add(name) && skillRequest != null)
                    add(step(name.equals("studio_read_text") ? "read_text" : "write_text", Instant.now()));
            }
            if (sandbox && fileAccess() && type.equals("agent.message")
                    && LegacyExecutionProjection.root(event) && event.at("/payload/generatedFiles").isArray())
                outputs = event.at("/payload/generatedFiles");
            if (!type.equals("span.model_request_start") && !type.equals("span.model_request_end")) continue;
            if (!LegacyExecutionProjection.root(event)) continue;
            if (agentSteps != null && !BuilderAgentSteps.belongsToRoot(event, sessionId, runId)) continue;
            if (agentSteps != null) agentSteps.model(event, type);
            if (!modelObserved) {
                modelObserved = true;
                add(step("model", Instant.now()));
            }
        }
    }

    // AgentScope can use "name" and omit it on a result. Correlate unnamed results
    // only with calls in this same replay. A result alone never counts as a call.
    private boolean observeSkillRead(JsonNode event, String type, String sessionId, String runId,
            Set<String> skillCalls) {
        var payload = event.path("payload");
        String name = payload.path("toolName").asText(payload.path("name").asText());
        if (payload.hasNonNull("name") && !name.equals(payload.path("name").textValue()))
            throw fail(502, "BUILDER_UNEXPECTED_TOOL_ACTIVITY");
        String id = payload.path("toolCallId").asText(
                payload.path("tool_call_id").asText(payload.path("tool_use_id").asText()));
        boolean unnamedResult = !sandbox && type.equals("agent.tool_result") && name.isBlank()
                && skillCalls.contains(id);
        if (!LOAD_SKILL.equals(name) && !unnamedResult) return false;
        if (!ExecutionEventProjector.unambiguousRoot(event))
            throw fail(502, "BUILDER_UNEXPECTED_TOOL_ACTIVITY");
        for (var node : List.of(event, payload)) {
            for (var key : List.of("runId", "run_id"))
                if (node.hasNonNull(key) && !runId.equals(node.path(key).textValue()))
                    throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            for (var key : List.of("sessionId", "session_id"))
                if (node.hasNonNull(key) && !sessionId.equals(node.path(key).textValue()))
                    throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        }
        if (type.equals("agent.tool_use") || type.equals("tool.call")) {
            if (!sandbox && !id.isBlank()) skillCalls.add(id);
            if (observedTools.add(LOAD_SKILL) && !homeBuilder) add(step("load_skill", Instant.now()));
        } else skillCalls.remove(id);
        return true;
    }

    void reply() {
        complete = true;
        add(step("reply", Instant.now()));
    }

    public void validated(ObjectNode turn) {
        if (!complete) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if (sandbox && !closed && binding == null) throw fail(502, "BUILDER_SANDBOX_CLEANUP_UNCONFIRMED");
        if (fileAccess() && inputs == null) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if (skillRequest != null) {
            if (!skillRequest.equals(turn.path("requestKey").textValue()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            if (outputs != null) {
                if (!outputs.isEmpty() && !observedTools.contains("studio_write_text"))
                    throw fail(502, "BUILDER_UNEXPECTED_TOOL_ACTIVITY");
                outputs = verifySkillOutputs.apply(outputs);
            }
        }
        if (exports != null && !exports.key.equals(turn.path("requestKey").textValue()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if (fileRun != null) turn.put("runId", fileRun);
        add(step("validated", Instant.now()));
        turn.set("records", records.deepCopy());
        if (agentSteps != null) agentSteps.attach(turn);
        turn.put("environment", environment);
        if (sandbox) turn.put("runner", "harness");
        if (inputs != null && skillRequest == null) turn.set("attachments", inputs);
        if (outputs != null) turn.set("generatedFiles", outputs);
        turn.set("tools", JSON.valueToTree(observedTools));
        turn.putArray("scripts");
    }
}
