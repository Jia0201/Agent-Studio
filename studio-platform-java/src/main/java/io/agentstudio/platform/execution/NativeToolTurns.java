package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.InternalSkillAccess;
import io.agentstudio.platform.resources.SessionFileAccess;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.ScriptSteps;
import io.agentstudio.platform.resources.SkillRuntimeFiles;
import io.agentstudio.platform.resources.SkillScripts;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Short-lived grants for the authenticated native data plane. The Service owns all run state. */
final class NativeToolTurns {
    static final String PATH = "/internal/agent-models/native-tools";
    static final String PREFIX = "[[studio-sandbox:";
    private static final String UUID_PATTERN = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final Pattern MARKER = Pattern.compile("^" + Pattern.quote(PREFIX) + UUID_PATTERN + "]]\n");
    private final Map<String, Grant> grants = new ConcurrentHashMap<>();
    private final Map<String, Approval> approvals = new ConcurrentHashMap<>();
    private final Semaphore waiters = new Semaphore(8);
    private final Jdbc db;
    @FunctionalInterface
    interface Events {
        JsonNode read(WorkspacePrincipal owner, String session) throws Exception;
    }
    private final Events events;
    private final SessionFiles files;
    private final InternalSkillAccess skills;

    NativeToolTurns(Jdbc db, Events events, SessionFiles files, InternalSkillAccess skills) {
        this.db = db;
        this.events = events;
        this.files = files;
        this.skills = skills;
    }

    @FunctionalInterface
    interface Program {
        JsonNode execute(ObjectNode request) throws Exception;
    }

    private record Retry(String sourceHash, String operation, String approval) {}

    static final class Grant {
        final WorkspacePrincipal owner;
        final String id, session, runtime, key, member, python;
        final boolean fileAccess, workspace;
        final int stepLimit;
        int step;
        boolean scriptBusy, scriptStopped;
        private Retry retry;
        final JsonNode attachments;
        final Map<String, JsonNode> scripts = new LinkedHashMap<>();
        final long expires = System.currentTimeMillis() + 600_000;
        final CompletableFuture<JsonNode> admitted = new CompletableFuture<>();
        final Set<String> operations = ConcurrentHashMap.newKeySet();
        volatile String run;
        volatile boolean cancelled;
        Grant(WorkspacePrincipal owner, JsonNode link, String key, String member, ObjectNode turn) {
            this.owner = owner;
            this.key = key;
            this.member = member;
            session = link.get("id").asText();
            runtime = link.get("officialRuntimeSessionId").asText();
            fileAccess = turn.has("fileContext");
            attachments = fileAccess ? turn.at("/fileContext/attachments") : JSON.createArrayNode();
            python = turn.at("/scriptContext/mode").asText("");
            workspace = turn.at("/scriptContext/workspace").asBoolean(false);
            stepLimit = turn.at("/scriptContext/stepLimit").asInt(1) == ScriptSteps.LIMIT ? ScriptSteps.LIMIT : 1;
            id = turn.at("/fileContext/runId").asText(turn.at("/scriptContext/grantId")
                    .asText(UUID.randomUUID().toString()));
        }

        ObjectNode request(String operation) {
            return JSON.createObjectNode().put("tenantId", owner.tenantId()).put("workspaceId", owner.workspaceId())
                    .put("userId", owner.userId()).put("officialRuntimeSessionId", runtime)
                    .put("requestKey", key).put("memberKey", member).put("runId", id).put("operationId", operation);
        }

        // A new native tool call has its own ID. A confirmed non-start must still use the
        // original step/operation and approval, checked again against the persisted turn.
        JsonNode program(ObjectNode request, String source, Program program) throws Exception {
            String digest = hash(source);
            synchronized (this) {
                if (scriptBusy || scriptStopped || step >= stepLimit)
                    throw fail(409, "NATIVE_TOOL_DUPLICATE");
                if (retry != null) {
                    if (!retry.sourceHash().equals(digest)) throw fail(409, "IDEMPOTENCY_CONFLICT");
                    request.put("operationId", retry.operation());
                    if (retry.approval() != null) request.put("approvalId", retry.approval());
                } else if (step == 0) request.put("operationId", id);
                if (stepLimit > 1) request.put("step", step + 1);
                scriptBusy = true;
            }
            boolean completed = false;
            Retry pending = null;
            try {
                var result = program.execute(request.put("grantId", id).put("code", source));
                completed = !result.path("declined").booleanValue();
                return result;
            } catch (InternalSkillAccess.Busy busy) {
                pending = new Retry(digest, request.get("operationId").textValue(), request.path("approvalId").textValue());
                throw busy;
            } finally {
                synchronized (this) {
                    retry = pending;
                    if (completed) step++;
                    scriptBusy = false;
                    scriptStopped = !completed && retry == null;
                }
            }
        }
    }

    private static String scriptName(JsonNode script) throws Exception {
        String version = script.path("resourceVersionId").asText();
        if (version.isBlank() || script.has("selectPath") && !script.path("selectPath").booleanValue())
            throw fail(409, "SKILL_RESOURCE_SNAPSHOT_MISMATCH");
        return "studio_skill_" + hash(version).substring(0,24);
    }

    // This copy is registered under its own immutable official id. The existing agent,
    // its old sessions and all nested member definitions retain their original permissions.
    static void configure(ObjectNode definition) throws Exception {
        var names = new LinkedHashSet<>(List.of("studio_read_text", "studio_write_text", "studio_python"));
        var pins = definition.path("definitionFiles").path(SkillScripts.FILE);
        if (!pins.isMissingNode())
            for (var script : JSON.readTree(pins.asText())) names.add(scriptName(script));
        for (var server : definition.path("mcpServers"))
            for (var tool : server.path("enableTools"))
                if (names.contains(tool.asText())) throw fail(422, "MCP_RESERVED_TOOL_NAME");
        if (!"agent_toolset".equals(definition.at("/tools/0/type").textValue())
                || !(definition.at("/tools/0/configs") instanceof ArrayNode configs))
            throw fail(409, "OFFICIAL_DEFINITION_MISMATCH");
        for (var config : configs)
            if (names.contains(config.path("name").textValue())) throw fail(409, "SKILL_NAME_CONFLICT");
        for (String name : names) configs.addObject().put("name",name).put("enabled",true)
                .putObject("permissionPolicy").put("type","always_allow");
        // Only version-derived aliases belong in the native registration. Stage reads the
        // original bindings from the platform's immutable compiled snapshot for each turn.
        if (!pins.isMissingNode()) ((ObjectNode) definition.get("definitionFiles")).remove(SkillScripts.FILE);
    }

    synchronized Grant stage(WorkspacePrincipal owner, JsonNode link, String key, String member, ObjectNode turn,
            JsonNode compiled) throws Exception {
        var pins = compiled.path("definitionFiles").path(SkillScripts.FILE);
        if (!turn.has("fileContext") && !turn.has("scriptContext") && pins.isMissingNode()) return null;
        var grant = new Grant(owner, link, key, member, turn);
        if (!pins.isMissingNode()) {
            var scripts = JSON.readTree(pins.asText());
            if (!scripts.isArray() || scripts.isEmpty()) throw fail(409, "SKILL_RESOURCE_SNAPSHOT_MISMATCH");
            for (var script : scripts) {
                String name = scriptName(script);
                if (!member.equals(script.path("memberKey").textValue())
                        || grant.scripts.putIfAbsent(name, script) != null || skills == null)
                    throw fail(409, "SKILL_RESOURCE_SNAPSHOT_MISMATCH");
            }
        }
        String message = marker(grant.id) + turn.get("message").asText();
        if (message.length() > 32768) throw fail(400, "INVALID_MESSAGE");
        grants.values().removeIf(g -> g.expires <= System.currentTimeMillis() || g.cancelled);
        if (grants.size() >= 512 || grants.putIfAbsent(grant.id, grant) != null)
            throw fail(503, "NATIVE_TOOL_CAPACITY");
        turn.remove(List.of("fileContext", "scriptContext"));
        turn.put("message", message);
        return grant;
    }

    static String marker(String id) { return PREFIX + id + "]]\n"; }
    static String strip(String text) { return MARKER.matcher(text).replaceFirst(""); }

    // Bind the admitted user event, never whichever run happens to be newest.
    static String identify(JsonNode raw, String grant, JsonNode receipt) {
        var events = LegacyExecutionProjection.ordered(raw);
        String run = null;
        for (var event : events) {
            if (!LegacyExecutionProjection.root(event)) continue;
            String type = LegacyExecutionProjection.type(event);
            if ("session.run_started".equals(type)) {
                if (run != null) throw fail(409, "NATIVE_TURN_ENDED");
                var input = LegacyExecutionProjection.inputEvent(events, event);
                if (input == null || !input.at("/payload/text").asText("").startsWith(marker(grant))) continue;
                run = event.at("/payload/run_id").asText("");
                if (!run.matches(UUID_PATTERN)
                        || receipt.hasNonNull("runId") && !run.equals(receipt.path("runId").textValue())
                        || receipt.hasNonNull("inputEventSeq") && !receipt.path("inputEventSeq").asText().equals(input.path("seq").asText())
                        || receipt.hasNonNull("inputEventId") && !receipt.path("inputEventId").asText().equals(input.path("id").asText())
                        || input.path("seq").asLong() <= receipt.at("/studio/beforeSequence").asLong())
                    throw fail(403, "NATIVE_TURN_MISMATCH");
            } else if (run != null && Set.of("session.error","session.status_idle","session.status_terminated",
                    "session.interrupted","user.interrupt").contains(type)) {
                throw fail(409, "NATIVE_TURN_ENDED");
            }
        }
        return run;
    }

    private String active(Grant g, boolean opening) throws Exception {
        var receipt = g.admitted.get(12, TimeUnit.SECONDS);
        for (int i = 0; i < (opening ? 8 : 1); i++) {
            if (i > 0) Thread.sleep(125L * i);
            var run = identify(events.read(g.owner, g.session), g.id, receipt);
            if (g.cancelled || g.expires <= System.currentTimeMillis() || grants.get(g.id) != g)
                throw fail(403, "MANAGED_GRANT_FORBIDDEN");
            if (run != null && (opening || run.equals(g.run))) return run;
        }
        throw fail(409, "NATIVE_TURN_NOT_IDENTIFIED");
    }

    private void record(Grant g, JsonNode artifacts) throws Exception {
        db.tx(c -> {
            var row = one(c, """
                    SELECT receipt_json FROM studio_agent_delivery_view WHERE tenant_id=? AND workspace_id=?
                    AND user_id=? AND session_id=? AND request_key=? AND delivery_status='acknowledged' FOR UPDATE
                    """, g.owner.tenantId(), g.owner.workspaceId(), g.owner.userId(), g.session, g.key);
            if (row == null) throw fail(403, "MANAGED_GRANT_FORBIDDEN");
            var receipt = JSON.readTree(text(row, "receipt_json"));
            var studio = (ObjectNode) receipt.path("studio");
            if (artifacts == null && !studio.has("nativeTurn")) {
                studio.putObject("nativeTurn").put("runId", g.run).put("grantId", g.id)
                        .put("memberKey", g.member).put("expiresAt", g.expires)
                        .put("fileAccess", g.fileAccess).set("attachments", g.attachments);
            } else {
                var turn = studio.path("nativeTurn");
                if (artifacts == null || !g.id.equals(turn.path("grantId").textValue())
                        || !g.run.equals(turn.path("runId").textValue())) throw fail(409, "NATIVE_TURN_MISMATCH");
                ((ObjectNode) turn).withArray("generatedFiles").addAll((ArrayNode) artifacts);
            }
            if (update(c, """
                    UPDATE studio_agent_delivery_view SET receipt_json=? WHERE tenant_id=? AND workspace_id=?
                    AND user_id=? AND session_id=? AND request_key=? AND delivery_status='acknowledged'
                    """, document(c, JSON.writeValueAsString(receipt)), g.owner.tenantId(), g.owner.workspaceId(),
                    g.owner.userId(), g.session, g.key) != 1) throw fail(409, "NATIVE_TURN_MISMATCH");
            return null;
        });
    }

    private ObjectNode open(Grant g) throws Exception {
        synchronized (g) {
            if (g.run != null) throw fail(409, "NATIVE_TURN_ALREADY_OPEN");
            g.run = active(g, true);
            record(g, null);
        }
        var result = JSON.createObjectNode().put("runId", g.run).put("fileAccess", g.fileAccess)
                .put("python", !g.python.isEmpty());
        if (!g.python.isEmpty() && g.stepLimit > 1)
            result.put("stepLimit", g.stepLimit).put("workspace", g.workspace);
        result.set("attachments", g.attachments);
        var list = result.putArray("skills");
        g.scripts.forEach((name, pin) -> {
            var tool = list.addObject().put("toolName", name).put("description", pin.path("description").asText());
            if (pin.path("selectPath").booleanValue()) tool.put("selectPath", true);
        });
        for (var file : g.attachments)
            if (file.path("name").asText().matches("(?i).*\\.(png|jpe?g|webp|gif|pdf)")) {
                var media = SessionFileAccess.executeManaged(files, g.request(UUID.randomUUID().toString()).put("action","media"));
                result.set("media", media.get("media"));
                break;
            }
        return result;
    }

    JsonNode handle(JsonNode body) throws Exception {
        var g = grants.get(body.path("grantId").asText(""));
        if (g == null || !g.runtime.equals(body.path("sessionId").textValue()))
            throw fail(403, "MANAGED_GRANT_FORBIDDEN");
        if ("open".equals(body.path("action").textValue())) return open(g);
        String operation = body.path("operationId").asText("");
        String name = body.path("toolName").asText("");
        var args = body.path("arguments");
        if (!"invoke".equals(body.path("action").textValue()) || g.run == null
                || !g.run.equals(body.path("runId").textValue()) || !args.isObject()
                || !operation.matches(UUID_PATTERN))
            throw fail(403, "MANAGED_GRANT_FORBIDDEN");
        active(g, false);
        if (g.operations.size() >= 128 || !g.operations.add(operation)) throw fail(409, "NATIVE_TOOL_DUPLICATE");
        var req = g.request(operation);
        JsonNode result;
        if (g.fileAccess && "studio_read_text".equals(name)) {
            fields(args, "id", "offset");
            req.put("action", "read").set("id", args.get("id"));
            if (args.has("offset")) req.set("offset",args.get("offset"));
            result = SessionFileAccess.executeManaged(files, req);
        } else if (g.fileAccess && "studio_write_text".equals(name)) {
            fields(args, "name", "text");
            req.put("action", "write").setAll((ObjectNode) args);
            result = SessionFileAccess.executeManaged(files, req);
        } else if ("studio_python".equals(name) && !g.python.isEmpty()) {
            fields(args, "code");
            String source = args.path("code").textValue();
            if (source == null || source.isBlank()) throw fail(400, "INVALID_PYTHON_CODE");
            result = g.program(req, source, request -> program(g, request, source));
        } else if (g.scripts.containsKey(name)) {
            fields(args, "input");
            var pin = g.scripts.get(name);
            if (pin.path("selectPath").booleanValue()) {
                var selection = args.path("input");
                fields(selection, "path", "input");
                String path = selection.path("path").textValue();
                if (path == null || !path.equals(path.strip()) || !selection.path("input").isObject())
                    throw fail(400, "INVALID_SKILL_EXECUTION");
                SkillRuntimeFiles.path(path);
            }
            req.set("resourceVersionId", pin.get("resourceVersionId"));
            req.set("input", args.get("input"));
            if (g.fileAccess) req.put("fileAccess", true);
            result = skills.executeManaged(req);
        } else throw fail(403, "MANAGED_TOOL_FORBIDDEN");
        if (result.path("artifacts").isArray() && !result.get("artifacts").isEmpty())
            record(g, result.get("artifacts"));
        return JSON.createObjectNode().set("result", result);
    }

    private JsonNode program(Grant g, ObjectNode req, String source) throws Exception {
        boolean approvalRequired = "confirm".equals(g.python) || "auto".equals(g.python) && g.attachments.isEmpty();
        if (approvalRequired && !req.has("approvalId")) {
            String approval = confirm(g, source);
            if (approval == null) return JSON.createObjectNode().put("declined", true)
                    .put("output", "User declined Python execution. Do not retry.");
            req.put("approvalId", approval);
            active(g, false);
        }
        return skills.python().executeManaged(req);
    }

    record Approval(Grant grant, String id, String code, long expires, CompletableFuture<Boolean> decision) {
        ObjectNode receipt() throws Exception {
            return JSON.createObjectNode().put("accepted", true).put("confirmationId", id)
                    .put("expiresAt", expires).put("inputSha256", hash(code));
        }
    }

    private String confirm(Grant g, String code) throws Exception {
        if (!waiters.tryAcquire()) throw new InternalSkillAccess.Busy();
        String id = UUID.randomUUID().toString();
        var ticket = new Approval(g, id, code, Math.min(System.currentTimeMillis() + 150000, g.expires),
                new CompletableFuture<>());
        approvals.put(id, ticket);
        try {
            if (g.cancelled) throw fail(409, "NATIVE_TURN_ENDED");
            return ticket.decision.get(ticket.expires - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ? id : null;
        } finally {
            approvals.remove(id);
            waiters.release();
        }
    }

    boolean hasApproval(String id) {
        return approvals.containsKey(id);
    }

    Approval current(WorkspacePrincipal owner, String session, String run, String id) throws Exception {
        var ticket = approvals.get(id);
        if (ticket == null || !ticket.grant.owner.equals(owner) || !ticket.grant.session.equals(session)
                || !run.equals(ticket.grant.run) || ticket.expires <= System.currentTimeMillis()
                || ticket.decision.isDone()) throw fail(404, "PYTHON_PREVIEW_UNAVAILABLE");
        active(ticket.grant, false);
        return ticket;
    }

    void revoke(WorkspacePrincipal owner, String session, String run) {
        for (var grant : grants.values())
            if (grant.owner.equals(owner) && grant.session.equals(session) && run.equals(grant.run)) {
                grant.cancelled = true;
                for (var ticket : approvals.values()) if (ticket.grant == grant) ticket.decision.complete(false);
            }
    }

    void decorate(WorkspacePrincipal owner, String session, ArrayNode runs) throws Exception {
        Map<String, ObjectNode> byId = new HashMap<>();
        for (var run : runs) byId.put(run.path("id").asText(), (ObjectNode) run);
        if (byId.isEmpty()) return;
        grants.values().removeIf(grant -> {
            if (!grant.owner.equals(owner) || !grant.session.equals(session) || grant.run == null) return false;
            var run = byId.get(grant.run);
            return run != null && Set.of("completed", "failed", "cancelled", "timed_out", "succeeded")
                    .contains(run.path("status").asText());
        });
        var rows = db.read(c -> rows(c, """
                SELECT receipt_json FROM studio_agent_delivery_view WHERE tenant_id=? AND workspace_id=?
                AND user_id=? AND session_id=? AND delivery_status='acknowledged' AND receipt_json IS NOT NULL
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session));
        for (var row : rows) {
            var turn = JSON.readTree(text(row,"receipt_json")).at("/studio/nativeTurn");
            var run = byId.get(turn.path("runId").asText());
            if (run == null) continue;
            for (var key : List.of("attachments","generatedFiles"))
                if (turn.path(key).isArray() && !turn.path(key).isEmpty()) run.set(key,turn.get(key));
        }
        for (var ticket : approvals.values()) {
            var g = ticket.grant;
            if (!g.owner.equals(owner) || !g.session.equals(session) || g.cancelled
                    || ticket.decision.isDone() || ticket.expires <= System.currentTimeMillis()) continue;
            var run = byId.get(g.run);
            if (run != null && "running".equals(run.path("status").asText()))
                run.put("status", "waiting_tool_confirmation").withArray("toolConfirmations").addObject()
                        .put("id",ticket.id).put("toolName","studio_python").put("canDecide",true)
                        .put("expiresAt", Instant.ofEpochMilli(ticket.expires).toString()).put("inputSha256", hash(ticket.code));
        }
    }
}
