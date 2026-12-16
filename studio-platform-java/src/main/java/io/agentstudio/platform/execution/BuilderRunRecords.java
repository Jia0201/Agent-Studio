package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.resources.SessionFiles;

import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/** One command owns both its ephemeral progress and the ordered records in its final receipt. */
public final class BuilderRunRecords {
    private final ArrayNode records = JSON.createArrayNode();
    private final Consumer<JsonNode> progress;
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
    private final java.util.Set<String> fileTools = new java.util.LinkedHashSet<>();

    public void files(String id, ArrayNode files) {
        if (fileAccess()) throw fail(409, "FILE_SESSION_FORBIDDEN");
        builderId = id;
        pendingFiles = files;
    }

    public void skillFiles(String requestKey) {
        if (fileAccess() || requestKey == null) throw fail(409, "FILE_SESSION_FORBIDDEN");
        skillRequest = requestKey;
    }

    /** A successful, closed Skill run can export validated texts without granting guest tools. */
    public void skillExports(String key, SessionFiles storage, WorkspacePrincipal owner, BuilderRuntime.Result result) {
        if (fileAccess() || exports != null || outputs != null || !sandbox || !closed || !complete || key == null)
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
        this.progress = progress;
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

    /** Count only the alias directory visible in this turn. Do not include resource metadata. */
    public void catalog(ObjectNode references) {
        int models = 0, skills = 0, mcp = 0, memory = 0;
        for (var aliases = references.fieldNames(); aliases.hasNext(); ) {
            String key = aliases.next();
            if (key.startsWith("model")) models++;
            else if (key.startsWith("skill")) skills++;
            else if (key.startsWith("mcp")) mcp++;
            else if (key.startsWith("memory")) memory++;
        }
        add(step("catalog", Instant.now()).put("models", models).put("skills", skills)
                .put("mcp", mcp).put("memory", memory));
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

    /** Polls replay the full snapshot. Never expose event payloads or count a child's model call. */
    void observe(String sessionId, String runId, JsonNode events) {
        if (fileRun != null && !fileRun.equals(runId)) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        for (var event : LegacyExecutionProjection.forRun(events, runId)) {
            if (event.has("sessionId") && !sessionId.equals(event.path("sessionId").textValue()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            String type = LegacyExecutionProjection.type(event);
            // Building a draft never conveys the draft's business tool permissions.
            if (type.equals("agent.tool_use") || type.equals("agent.tool_result")
                    || type.equals("tool.call") || type.equals("tool.result")) {
                String name = event.at("/payload/toolName").asText();
                if (!sandbox || !fileAccess() || !LegacyExecutionProjection.root(event)
                        || !java.util.Set.of("studio_read_text", "studio_write_text").contains(name))
                    throw fail(502, "BUILDER_UNEXPECTED_TOOL_ACTIVITY");
                if (fileTools.add(name) && skillRequest != null)
                    add(step(name.equals("studio_read_text") ? "read_text" : "write_text", Instant.now()));
            }
            if (sandbox && fileAccess() && type.equals("agent.message")
                    && LegacyExecutionProjection.root(event) && event.at("/payload/generatedFiles").isArray())
                outputs = event.at("/payload/generatedFiles");
            if (!modelObserved && LegacyExecutionProjection.root(event)
                    && (type.equals("span.model_request_start") || type.equals("span.model_request_end"))) {
                modelObserved = true;
                add(step("model", Instant.now()));
            }
        }
    }

    void reply() {
        complete = true;
        add(step("reply", Instant.now()));
    }

    public void validated(ObjectNode turn) {
        if (!complete) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if (sandbox && !closed) throw fail(502, "BUILDER_SANDBOX_CLEANUP_UNCONFIRMED");
        if (fileAccess() && inputs == null) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if (skillRequest != null) {
            if (!skillRequest.equals(turn.path("requestKey").textValue()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            if (outputs != null) {
                if (!outputs.isEmpty() && !fileTools.contains("studio_write_text"))
                    throw fail(502, "BUILDER_UNEXPECTED_TOOL_ACTIVITY");
                outputs = verifySkillOutputs.apply(outputs);
            }
        }
        if (exports != null && !exports.key.equals(turn.path("requestKey").textValue()))
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        if (fileRun != null) turn.put("runId", fileRun);
        add(step("validated", Instant.now()));
        turn.set("records", records.deepCopy());
        turn.put("environment", environment);
        if (sandbox) turn.put("runner", "harness");
        if (inputs != null && skillRequest == null) turn.set("attachments", inputs);
        if (outputs != null) turn.set("generatedFiles", outputs);
        turn.set("tools", JSON.valueToTree(fileTools));
        turn.putArray("scripts");
    }
}
