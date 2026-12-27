package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RuntimePolicy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.util.Set;
import java.util.List;
import java.util.concurrent.Semaphore;

/** Authenticated per-turn Python grants. This is separate from approving an immutable Skill. */
public final class PythonAnalysis {
    public static final String PATH = "/internal/agent-skills/python";
    private static final Set<String> MODES = Set.of("auto", "confirm", "full");
    private final Resources resources;
    private final SkillScripts scripts;
    private final SkillExecution.Sandbox node;
    private final Semaphore slots;
    private SessionFiles files;

    PythonAnalysis(Resources resources, SkillScripts scripts, SkillExecution.Sandbox node) {
        this(resources, scripts, node, new Semaphore(2));
    }

    PythonAnalysis(Resources resources, SkillScripts scripts, SkillExecution.Sandbox node, Semaphore slots) {
        this.resources = resources;
        this.scripts = scripts;
        this.node = node;
        this.slots = slots;
    }

    void sessionFiles(SessionFiles files) {
        this.files = files;
    }

    public boolean enabled(WorkspacePrincipal owner, JsonNode saved) {
        return enabled(owner, saved, false);
    }

    public boolean enabled(WorkspacePrincipal owner, JsonNode saved, boolean managed) {
        var definition = saved.path("definition");
        var sandbox = definition.path("sandbox");
        if (scripts.limit(sandbox.path("mode").asText("full")).equals("disabled")) return false;
        boolean available = sandbox.isMissingNode() && scripts.pythonPolicy(owner) != null;
        for (var language : sandbox.path("languages"))
            if (scripts.program(owner, language.asText()) != null) available = true;
        if (!available) return false;
        if (managed || scripts.mode == SessionMode.EXECUTION) {
            if (scripts.mode != SessionMode.EXECUTION
                    || (managed && !RuntimePolicy.agentScope(definition))
                    || !definition.path("members").isArray())
                return false;
            int entries = 0;
            for (var item : definition.path("members")) {
                String key = item.path("key").asText("");
                var ui = definition.at("/presentation/members").path(key);
                if (!key.matches("[A-Za-z0-9_-]{1,64}") || !item.path("mcpBindings").isEmpty()
                        || !item.path("memoryBindings").isEmpty() || !ui.path("memoryResourceIds").isEmpty()
                        || !"off".equals(ui.path("memoryWrite").asText("off"))) return false;
                if (key.equals(definition.path("entryMemberKey").textValue())) entries++;
            }
            return entries == 1;
        }
        var member = definition.at("/members/0");
        var presentation = definition.at("/presentation/members").path(member.path("key").asText());
        return RuntimePolicy.singleExecution(definition, scripts.mode)
                && member.path("key").asText("").equals(definition.path("entryMemberKey").asText())
                && member.path("mcpBindings").isEmpty()
                && member.path("memoryBindings").isEmpty()
                && presentation.path("memoryResourceIds").isEmpty()
                && "off".equals(presentation.path("memoryWrite").asText("off"))
                && !io.agentstudio.platform.validation.RuntimePolicy.needsStrategy(definition);
    }

    /** Only authenticated dispatch can mint a turn. No policy IDs or workspace keys from callers. */
    public static final class Turn {
        private final String mode;
        private final String agent;
        private final long revision;
        private final String configuration;
        private final String policy;

        private final ObjectNode programs = JSON.createObjectNode();
        private final boolean published;
        private final boolean workspace;
        private final boolean write;
        private final String resourceOwner;

        public boolean published() { return published; }

        private Turn(String mode, JsonNode saved, SkillScripts scripts, WorkspacePrincipal owner, boolean published)
                throws Exception {
            this.published = published;
            resourceOwner = owner.userId();
            this.mode = mode;
            agent = saved.get("id").asText();
            revision = saved.get("revision").asLong();
            configuration = saved.get("contentSha256").asText();
            var sandbox = saved.at("/definition/sandbox");
            workspace = sandbox.path("workspace").asBoolean(false);
            write = sandbox.path("write").asBoolean(true);
            for (var language : sandbox.path("languages")) {
                var approved = scripts.program(owner, language.asText());
                if (approved != null) programs.put(language.asText(), SkillScripts.digest(approved));
            }
            if (sandbox.isMissingNode() && !published) policy = SkillScripts.digest(scripts.pythonPolicy(owner));
            else {
                if (programs.isEmpty()) throw fail(403, "SCRIPT_NOT_AUTHORIZED");
                policy = SkillScripts.digest(programs);
            }
        }

        public String requestHash(String original) throws Exception {
            // Prefix outside UTF-8 to separate this from legacy hash(plainText) requests.
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            digest.update((byte) 0xff);
            byte[] key = ("agent-python/v1/" + mode + "/" + original).getBytes(StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(digest.digest(key));
        }

        /** Check only new deliveries. A later edit must not invalidate an in-flight operation. */
        public void requireCurrent(WorkspacePrincipal owner, Jdbc db)
                throws Exception {
            if (published) {
                var pinned = db.read(c -> one(c, """
                        SELECT content_digest FROM studio_agent_config WHERE tenant_id=? AND space_id=?
                         AND created_by=? AND agent_id=? AND revision=?
                        """, owner.tenantId(), owner.workspaceId(), resourceOwner, agent, revision));
                if (pinned == null || !configuration.equals(text(pinned, "content_digest")))
                    throw fail(409, "SESSION_CONFIGURATION_CHANGED");
                return;
            }
            var current = db.read(c -> one(c, """
                    SELECT r.content_sha256 FROM studio_agent_app_view a JOIN studio_agent_config_view r
                       ON r.tenant_id=a.tenant_id AND r.workspace_id=a.workspace_id
                      AND r.agent_id=a.agent_id AND r.revision=a.current_revision
                     WHERE a.tenant_id=? AND a.workspace_id=? AND a.created_by=?
                       AND a.agent_id=? AND a.current_revision=?
                    """, owner.tenantId(),owner.workspaceId(),owner.userId(),agent,revision));
            if (current == null || !configuration.equals(text(current,"content_sha256")))
                throw fail(409, "SESSION_CONFIGURATION_CHANGED");
        }

        public void bind(JsonNode link, String key, ObjectNode turn, ObjectNode studio) {
            if (!agent.equals(link.path("agentId").asText()) ||
                    revision != link.path("configurationRevision").asLong())
                throw fail(409, "SESSION_CONFIGURATION_CHANGED");
            var context = turn.get("fileContext");
            String grant = context == null ? id() : context.get("runId").asText();
            boolean attachments = context != null && !context.path("attachments").isEmpty();
            var script = turn.putObject("scriptContext").put("grantId", grant).put("mode", mode).put("requestKey", key);
            script.put("stepLimit", ScriptSteps.LIMIT).put("workspace", workspace);
            var grantData = studio.putObject("python").put("stepLimit", ScriptSteps.LIMIT).put("grantId", grant).put("mode", mode)
                    .put("configuration", configuration).put("policy", policy)
                    .put("fileAccess", context != null).put("attachments", attachments)
                    .put("expiresAt", Instant.now().plusSeconds(600).toEpochMilli());
            if (!programs.isEmpty()) {
                var languages = script.putArray("languages");
                programs.fieldNames().forEachRemaining(languages::add);
                grantData.put("workspace", workspace).put("write", write).put("published", published)
                        .put("resourceOwner", resourceOwner).set("programs", programs);
            }
        }
    }

    public Turn permit(WorkspacePrincipal owner, JsonNode saved, JsonNode mode) throws Exception {
        return permit(owner, saved, mode, false);
    }

    public Turn permit(WorkspacePrincipal owner, JsonNode saved, JsonNode mode, boolean managed)
            throws Exception {
        if (!mode.isTextual() || !MODES.contains(mode.textValue())) throw fail(400, "INVALID_SCRIPT_MODE");
        if (!enabled(owner, saved, managed)) throw fail(403, "PYTHON_NOT_AUTHORIZED");
        var ceiling = saved.at("/definition/sandbox/mode").asText("full");
        var order = List.of("disabled","confirm","auto","full");
        String selected = order.indexOf(mode.asText()) > order.indexOf(ceiling) ? ceiling : mode.asText();
        return new Turn(scripts.limit(selected), saved, scripts, owner, false);
    }

    public Turn published(WorkspacePrincipal owner, JsonNode saved) throws Exception {
        if (!saved.at("/definition/sandbox").isObject() || !enabled(owner, saved)) return null;
        return new Turn(scripts.limit(saved.at("/definition/sandbox/mode").asText()), saved, scripts, owner, true);
    }

    private record Grant(Accounts.Actor actor, JsonNode policy, String member, boolean fileAccess,
                         boolean attachments, long expiresAt, boolean workspace, boolean write) {}

    private static JsonNode delivery(Connection c, WorkspacePrincipal owner, String sessionId,
            String key, String expectedHash, boolean lock, boolean acknowledgedOnly) throws Exception {
        var delivery = one(c, """
                SELECT receipt_json,request_sha256,delivery_status FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND request_key=? AND delivery_status IN ('dispatching','acknowledged')
                """ + (lock ? " FOR UPDATE" : ""), owner.tenantId(), owner.workspaceId(),
                owner.userId(), sessionId, key);
        if (delivery == null || delivery.get("receipt_json") == null
                || acknowledgedOnly && !"acknowledged".equals(text(delivery, "delivery_status"))
                || expectedHash != null && !expectedHash.equals(text(delivery, "request_sha256")))
            throw fail(403, "PYTHON_GRANT_NOT_FOUND");
        return JSON.readTree(text(delivery, "receipt_json"));
    }

    private Accounts.Actor authorize(Connection c, WorkspacePrincipal owner, String user, boolean lock) throws Exception {
        var current = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                user, owner.workspaceId(), owner.tenantId());
        if (current == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        var actor = Accounts.actor(current, "");
        if (lock) resources.writeContext(c, actor);
        return actor;
    }

    private Grant check(Connection c, WorkspacePrincipal owner, JsonNode request, boolean lock,
            ManagedTurn.Key nativeKey)
            throws Exception {
        if (nativeKey == null && !scripts.mode.scopedId(request.path("officialRuntimeSessionId").textValue()))
            throw fail(403, "PYTHON_SESSION_FORBIDDEN");
        var policy = scripts.pythonPolicy(owner);

        if (nativeKey != null) {
            var actor = authorize(c, owner, owner.userId(), lock);
            var session = ManagedTurn.session(c, scripts.mode, owner,
                    request.get("officialRuntimeSessionId").asText(), lock);
            if (!session.pythonCompatible()) throw fail(403, "PYTHON_SESSION_FORBIDDEN");
            var nativeTurn = ManagedTurn.active(c, owner, session, nativeKey, request.get("runId").asText(), lock);
            if (!nativeTurn.receipt().at("/studio/python/fileAccess").isBoolean()
                    || nativeTurn.fileAccess() != nativeTurn.receipt().at("/studio/python/fileAccess").booleanValue())
                throw fail(403, "PYTHON_GRANT_MISMATCH");
            return verify(c, owner, request, lock, policy, actor, session.id(), session.member(),
                    session.configuration(), nativeTurn.receipt(), nativeTurn);
        }
        var rows = rows(c, """
                SELECT s.session_id,s.official_session_id,a.entry_member_key,a.content_digest,a.created_by, CASE WHEN EXISTS (SELECT 1 FROM studio_agent_delivery_view d WHERE d.tenant_id=s.tenant_id
                    AND d.workspace_id=s.workspace_id AND d.user_id=s.user_id AND d.session_id=s.session_id
                    AND d.request_key='origin:python_debug' AND d.delivery_status='acknowledged') THEN 1 ELSE 0 END AS debug_grant
                  FROM studio_agent_session_view s
                  JOIN studio_agent_config a ON a.tenant_id=s.tenant_id AND a.space_id=s.workspace_id
                   AND a.agent_id=s.agent_id AND a.revision=s.configuration_revision
                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.official_runtime_session_id=?
                   AND NOT EXISTS (SELECT 1 FROM studio_agent_binding b WHERE b.tenant_id=a.tenant_id
                    AND b.space_id=a.space_id AND b.agent_id=a.agent_id AND b.revision=a.revision
                    AND b.binding_type='mcpBindings')
                   AND EXISTS (SELECT 1 FROM studio_agent_member m WHERE m.tenant_id=a.tenant_id
                    AND m.space_id=a.space_id AND m.agent_id=a.agent_id AND m.revision=a.revision
                    AND m.member_key=a.entry_member_key)
                 LIMIT 2
                """ + (lock ? " FOR UPDATE" : ""), owner.tenantId(), owner.workspaceId(), owner.userId(),
                request.get("officialRuntimeSessionId").asText());
        if (rows.size() != 1 || !text(rows.get(0), "official_session_id")
                .equals(request.get("officialRuntimeSessionId").textValue()))
            throw fail(403, "PYTHON_SESSION_FORBIDDEN");
        var row = rows.get(0);
        String session = text(row, "session_id");
        String run = request.get("runId").asText();
        var turn = delivery(c, owner, session, request.get("requestKey").asText(), null, lock, false);
        boolean published = turn.at("/studio/python/published").asBoolean(false);
        String creator = text(row, "created_by");
        if (published ? !creator.equals(turn.at("/studio/python/resourceOwner").textValue())
                : !owner.userId().equals(creator) || !"1".equals(text(row, "debug_grant")))
            throw fail(403, "PYTHON_SESSION_FORBIDDEN");
        var actor = authorize(c, owner, creator, lock);
        if (turn.has("runId") && !run.equals(turn.path("runId").textValue()))
            throw fail(403, "PYTHON_GRANT_MISMATCH");
        return verify(c, owner, request, lock, policy, actor, session, text(row, "entry_member_key"),
                text(row, "content_digest"), turn, null);
    }

    private Grant verify(Connection c, WorkspacePrincipal owner, JsonNode request, boolean lock,
            JsonNode policy, Accounts.Actor actor, String session, String member, String configuration,
            JsonNode turn, ManagedTurn nativeTurn) throws Exception {
        var grant = turn.at("/studio/python");
        String mode = grant.path("mode").asText("");
        String language = request.path("language").asText("python");
        var programs = grant.path("programs");
        if (programs.isObject()) {
            policy = scripts.program(owner, language);
            if (policy == null || !SkillScripts.digest(policy).equals(programs.path(language).textValue()))
                throw fail(403, "SCRIPT_NOT_AUTHORIZED");
        } else if (!language.equals("python") || policy == null || grant.has("published"))
            throw fail(403, "SCRIPT_NOT_AUTHORIZED");
        if (request.has("step") && grant.path("stepLimit").asInt() != ScriptSteps.LIMIT)
            throw fail(403, "PYTHON_GRANT_MISMATCH");
        if (!MODES.contains(mode) || !request.path("runId").equals(grant.path("grantId"))
                || !configuration.equals(grant.path("configuration").textValue())
                || !scripts.limit(mode).equals(mode)
                || !SkillScripts.digest(programs.isObject() ? programs : policy).equals(grant.path("policy").textValue())
                || !grant.path("fileAccess").isBoolean() || !grant.path("attachments").isBoolean())
            throw fail(403, "PYTHON_GRANT_MISMATCH");
        boolean attachments = grant.get("attachments").booleanValue();
        long expires = grant.path("expiresAt").asLong();
        if (nativeTurn != null) expires = Math.min(expires, nativeTurn.expiresAt());
        if (mode.equals("confirm") || mode.equals("auto") && !attachments) {
            if (!request.has("approvalId")) throw fail(403, "PYTHON_APPROVAL_REQUIRED");
            String approval = request.get("approvalId").asText();
            String officialRun = nativeTurn == null ? request.get("runId").asText() : nativeTurn.runId();
            var approved = delivery(c, owner, session, "decision:" + approval,
                    hash("tool:" + officialRun + ":" + approval + ":true"), lock, nativeTurn != null);
            if (!hash(PythonSandboxJob.signedSource(request)).equals(approved.path("inputSha256").textValue()))
                throw fail(403, "PYTHON_APPROVAL_MISMATCH");
            expires = Math.min(expires, approved.path("expiresAt").asLong());
        } else if (request.has("approvalId")) throw fail(400, "UNEXPECTED_PYTHON_APPROVAL");
        return new Grant(actor, policy, member,
                grant.get("fileAccess").booleanValue(), attachments, expires,
                grant.path("workspace").asBoolean(false), grant.path("write").asBoolean(true));
    }

    private JsonNode previous(Connection c, SkillExecution.Receipt receipt, boolean lock) throws Exception {
        var saved = SkillExecution.lookup(c, receipt.actor(), receipt.scope(), receipt.operation(), lock);
        if (saved == null) return null;
        if (!receipt.equals(saved.receipt())) throw fail(409, "IDEMPOTENCY_CONFLICT");
        if (!ScriptSteps.complete(saved.body()))
            throw fail(409, "PYTHON_EXECUTION_UNKNOWN");
        return JSON.readTree(resources.decrypt(saved.body().get("sealed").textValue(), receipt.aad()));
    }

    JsonNode execute(JsonNode request) throws Exception {
        return execute(request, false);
    }

    public JsonNode executeManaged(JsonNode request) throws Exception {
        if (!slots.tryAcquire()) throw fail(503, "SKILL_EXECUTION_BUSY");
        try {
            return execute(request, true);
        } finally {
            slots.release();
        }
    }

    private JsonNode execute(JsonNode request, boolean managed) throws Exception {
        PythonSandboxJob.validate(request, managed);
        var nativeKey = managed ? ManagedTurn.Key.from(request) : null;
        var owner = new WorkspacePrincipal(request.get("tenantId").asText(),
                request.get("workspaceId").asText(), request.get("userId").asText());
        String session = request.get("officialRuntimeSessionId").asText();
        String run = request.get("runId").asText();
        String operation = request.get("operationId").textValue();
        var receipt = ScriptSteps.receipt(owner.userId(),
                hash("agent-python/" + owner.tenantId() + "/" + owner.workspaceId() + "/" + session), request);
        var grant = resources.db.read(c -> check(c, owner, request, false, nativeKey));
        var replay = resources.db.read(c -> previous(c, receipt, false));
        if (replay != null) return replay;
        if (grant.expiresAt() <= System.currentTimeMillis()) throw fail(409, "PYTHON_GRANT_EXPIRED");
        var spec = PythonSandboxJob.spec(request, grant.policy(), grant.member(), id(), managed);
        if (grant.workspace()) spec.put("workspaceKey", hash("studio/session-files/v1/" + owner.tenantId() + "/"
                + owner.workspaceId() + "/" + owner.userId() + "/" + session));
        if (grant.fileAccess()) {
            if (files == null || !files.scriptFiles()) throw fail(409, "SESSION_FILES_DISABLED");
            var inputs = files.inputs(owner, session, run, nativeKey);
            if (grant.attachments() != !inputs.isEmpty()) throw fail(409, "PYTHON_FILES_MISMATCH");
            spec.put("collectArtifacts", true).set("attachments", inputs);
        }
        String execution = spec.get("executionId").asText();
        var pending = JSON.createObjectNode().put("status", "unknown")
                .put("runId", run).put("executionId", execution)
                .put("packageHash", spec.get("packageHash").asText())
                .put("environmentVersionId", spec.get("environmentVersionId").asText());
        // Reserve before the one-shot call. No open database transaction during container I/O.
        var prior = resources.db.tx(c -> {
            var verified = check(c, owner, request, true, nativeKey);
            if (verified.expiresAt() <= System.currentTimeMillis()) throw fail(409, "PYTHON_GRANT_EXPIRED");
            var existing = previous(c, receipt, true);
            if (existing != null) return existing;
            ScriptSteps.reserve(c, receipt, request, pending);
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, receipt.actor(), receipt.scope(), receipt.operation(), receipt.digest(), document(c, json(pending)));
            audit(c, verified.actor(), "python.execution.admitted", execution);
            return null;
        });
        if (prior != null) return prior;
        try {
            JsonNode result = request.has("step") ? node.program(spec) : grant.fileAccess()
                    ? node.executeWithFiles(spec) : JSON.createObjectNode().put("output", node.execute(spec));
            boolean failed = request.has("step") && result.has("error");
            var response = JSON.createObjectNode().put("operationId", operation);
            if (failed) {
                // Only the node client can attest a completed failure. Never persist stderr.
                response.set("error", result.get("error"));
                if (result.has("line")) response.set("line", result.get("line"));
            } else {
                if (!result.path("output").isTextual() || result.get("output").textValue()
                        .getBytes(StandardCharsets.UTF_8).length > spec.get("maxOutputBytes").intValue())
                    throw fail(502, "PYTHON_OUTPUT_LIMIT");
                response.set("output", result.get("output"));
                if (!grant.write() && !result.path("artifacts").isEmpty()) throw fail(403, "FILE_WRITE_FORBIDDEN");
                if (grant.fileAccess()) response.set("artifacts",
                        files.save(owner, session, run, operation, result.get("artifacts"), nativeKey));
            }
            pending.put("status", failed ? "script_failed" : "succeeded")
                    .put("sealed", resources.encrypt(json(response), receipt.aad()));
            resources.db.tx(c -> {
                if (update(c, """
                        UPDATE studio_biz_request_view SET response_json=?
                         WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                        """, document(c, json(pending)), receipt.actor(), receipt.scope(), receipt.operation(), receipt.digest()) != 1)
                    throw fail(409, "PYTHON_RECEIPT_MISSING");
                audit(c, grant.actor(), failed ? "python.execution.failed" : "python.execution.succeeded", execution);
                return null;
            });
            return response;
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(502, "PYTHON_EXECUTION_UNKNOWN");
        }
    }
}
