package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.Jdbc;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.util.Set;

/** Authenticated per-turn Python grants. This is separate from approving an immutable Skill. */
public final class PythonAnalysis {
    public static final String PATH = "/internal/agent-skills/python";
    private static final Set<String> MODES = Set.of("auto", "confirm", "full");
    private final Resources resources;
    private final SkillScripts scripts;
    private final SkillExecution.Sandbox node;
    private SessionFiles files;

    PythonAnalysis(Resources resources, SkillScripts scripts, SkillExecution.Sandbox node) {
        this.resources = resources;
        this.scripts = scripts;
        this.node = node;
    }

    void sessionFiles(SessionFiles files) {
        this.files = files;
    }

    public boolean enabled(WorkspacePrincipal owner, JsonNode saved) {
        var definition = saved.path("definition");
        var member = definition.at("/members/0");
        var presentation = definition.at("/presentation/members").path(member.path("key").asText());
        return scripts.pythonPolicy(owner) != null
                && definition.path("members").size() == 1
                && member.path("key").asText("").equals(definition.path("entryMemberKey").asText())
                && "single".equals(definition.at("/execution/collaboration").asText("single"))
                && !"multi".equals(definition.at("/presentation/kind").asText())
                && member.path("mcpBindings").isEmpty()
                && member.path("memoryBindings").isEmpty()
                && presentation.path("memoryResourceIds").isEmpty()
                && "off".equals(presentation.path("memoryWrite").asText("off"))
                && !io.agentstudio.platform.validation.RuntimePolicy.needsStrategy(definition);
    }

    /** Only the personal workbench route obtains this grant, never a channel or a builder. */
    public static final class Turn {
        private final String mode;
        private final String agent;
        private final long revision;
        private final String configuration;
        private final String policy;

        private Turn(String mode, JsonNode saved, JsonNode approved) throws Exception {
            this.mode = mode;
            agent = saved.get("id").asText();
            revision = saved.get("revision").asLong();
            configuration = saved.get("contentSha256").asText();
            policy = SkillScripts.digest(approved);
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
            turn.putObject("scriptContext").put("grantId", grant).put("mode", mode).put("requestKey", key);
            studio.putObject("python").put("grantId", grant).put("mode", mode)
                    .put("configuration", configuration).put("policy", policy)
                    .put("fileAccess", context != null).put("attachments", attachments)
                    .put("expiresAt", Instant.now().plusSeconds(600).toEpochMilli());
        }
    }

    public Turn permit(WorkspacePrincipal owner, JsonNode saved, JsonNode mode) throws Exception {
        if (!mode.isTextual() || !MODES.contains(mode.textValue())) throw fail(400, "INVALID_SCRIPT_MODE");
        if (!enabled(owner, saved)) throw fail(403, "PYTHON_NOT_AUTHORIZED");
        return new Turn(mode.textValue(), saved, scripts.pythonPolicy(owner));
    }

    private record Grant(Accounts.Actor actor, JsonNode policy, String member, boolean fileAccess,
                         boolean attachments, long expiresAt) {}

    private static JsonNode delivery(Connection c, WorkspacePrincipal owner, String sessionId,
            String key, String expectedHash, boolean lock) throws Exception {
        var delivery = one(c, """
                SELECT receipt_json,request_sha256 FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND request_key=? AND delivery_status IN ('dispatching','acknowledged')
                """ + (lock ? " FOR UPDATE" : ""), owner.tenantId(), owner.workspaceId(),
                owner.userId(), sessionId, key);
        if (delivery == null || delivery.get("receipt_json") == null
                || expectedHash != null && !expectedHash.equals(text(delivery, "request_sha256")))
            throw fail(403, "PYTHON_GRANT_NOT_FOUND");
        return JSON.readTree(text(delivery, "receipt_json"));
    }

    private Grant check(Connection c, WorkspacePrincipal owner, JsonNode request, boolean lock)
            throws Exception {
        if (!scripts.mode.scopedId(request.path("officialRuntimeSessionId").textValue()))
            throw fail(403, "PYTHON_SESSION_FORBIDDEN");
        var policy = scripts.pythonPolicy(owner);
        if (policy == null) throw fail(403, "PYTHON_NOT_AUTHORIZED");
        var current = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                owner.userId(), owner.workspaceId(), owner.tenantId());
        if (current == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        var actor = Accounts.actor(current, "");
        if (lock) resources.writeContext(c, actor);
        var rows = rows(c, """
                SELECT s.session_id,s.official_session_id,a.entry_member_key,a.content_digest
                  FROM studio_agent_session_view s
                  JOIN studio_agent_config a ON a.tenant_id=s.tenant_id AND a.space_id=s.workspace_id
                   AND a.agent_id=s.agent_id AND a.revision=s.configuration_revision AND a.created_by=s.user_id
                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.official_runtime_session_id=?
                   AND EXISTS (SELECT 1 FROM studio_agent_delivery_view d WHERE d.tenant_id=s.tenant_id
                    AND d.workspace_id=s.workspace_id AND d.user_id=s.user_id AND d.session_id=s.session_id
                    AND d.request_key='origin:python_debug' AND d.delivery_status='acknowledged')
                   AND NOT EXISTS (SELECT 1 FROM studio_agent_binding b WHERE b.tenant_id=a.tenant_id
                    AND b.space_id=a.space_id AND b.agent_id=a.agent_id AND b.revision=a.revision
                    AND b.binding_type='mcpBindings')
                   AND (SELECT COUNT(*) FROM studio_agent_member m WHERE m.tenant_id=a.tenant_id
                    AND m.space_id=a.space_id AND m.agent_id=a.agent_id AND m.revision=a.revision)=1
                 LIMIT 2
                """ + (lock ? " FOR UPDATE" : ""), owner.tenantId(), owner.workspaceId(), owner.userId(),
                request.get("officialRuntimeSessionId").asText());
        if (rows.size() != 1 || !text(rows.get(0), "official_session_id")
                .equals(request.get("officialRuntimeSessionId").textValue()))
            throw fail(403, "PYTHON_SESSION_FORBIDDEN");
        var row = rows.get(0);
        String session = text(row, "session_id");
        String run = request.get("runId").asText();
        var turn = delivery(c, owner, session, request.get("requestKey").asText(), null, lock);
        var grant = turn.at("/studio/python");
        String mode = grant.path("mode").asText("");
        if (!MODES.contains(mode) || !run.equals(grant.path("grantId").textValue())
                || turn.has("runId") && !run.equals(turn.path("runId").textValue())
                || !text(row, "content_digest").equals(grant.path("configuration").textValue())
                || !SkillScripts.digest(policy).equals(grant.path("policy").textValue())
                || !grant.path("fileAccess").isBoolean() || !grant.path("attachments").isBoolean())
            throw fail(403, "PYTHON_GRANT_MISMATCH");
        boolean attachments = grant.get("attachments").booleanValue();
        long expires = grant.path("expiresAt").asLong();
        if (mode.equals("confirm") || mode.equals("auto") && !attachments) {
            if (!request.has("approvalId")) throw fail(403, "PYTHON_APPROVAL_REQUIRED");
            String approval = request.get("approvalId").asText();
            var approved = delivery(c, owner, session, "decision:" + approval,
                    hash("tool:" + run + ":" + approval + ":true"), lock);
            if (!hash(request.get("code").textValue()).equals(approved.path("inputSha256").textValue()))
                throw fail(403, "PYTHON_APPROVAL_MISMATCH");
            expires = Math.min(expires, approved.path("expiresAt").asLong());
        } else if (request.has("approvalId")) throw fail(400, "UNEXPECTED_PYTHON_APPROVAL");
        return new Grant(actor, policy, text(row, "entry_member_key"),
                grant.get("fileAccess").booleanValue(), attachments, expires);
    }

    private JsonNode previous(Connection c, SkillExecution.Receipt receipt, boolean lock) throws Exception {
        var saved = SkillExecution.lookup(c, receipt.actor(), receipt.scope(), receipt.operation(), lock);
        if (saved == null) return null;
        if (!receipt.equals(saved.receipt())) throw fail(409, "IDEMPOTENCY_CONFLICT");
        if (!"succeeded".equals(saved.body().path("status").textValue()))
            throw fail(409, "PYTHON_EXECUTION_UNKNOWN");
        return JSON.readTree(resources.decrypt(saved.body().get("sealed").textValue(), receipt.aad()));
    }

    JsonNode execute(JsonNode request) throws Exception {
        PythonSandboxJob.validate(request);
        var owner = new WorkspacePrincipal(request.get("tenantId").asText(),
                request.get("workspaceId").asText(), request.get("userId").asText());
        String session = request.get("officialRuntimeSessionId").asText();
        String run = request.get("runId").asText();
        var receipt = new SkillExecution.Receipt(owner.userId(),
                hash("agent-python/" + owner.tenantId() + "/" + owner.workspaceId() + "/" + session),
                run, hash(request.get("requestKey").asText() + "/" + hash(request.get("code").textValue())));
        var grant = resources.db.read(c -> check(c, owner, request, false));
        var replay = resources.db.read(c -> previous(c, receipt, false));
        if (replay != null) return replay;
        if (grant.expiresAt() <= System.currentTimeMillis()) throw fail(409, "PYTHON_GRANT_EXPIRED");
        var spec = PythonSandboxJob.spec(request, grant.policy(), grant.member(), id());
        if (grant.fileAccess()) {
            if (files == null || !files.scriptFiles()) throw fail(409, "SESSION_FILES_DISABLED");
            var inputs = files.inputs(owner, session, run);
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
            var verified = check(c, owner, request, true);
            if (verified.expiresAt() <= System.currentTimeMillis()) throw fail(409, "PYTHON_GRANT_EXPIRED");
            var existing = previous(c, receipt, true);
            if (existing != null) return existing;
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, receipt.actor(), receipt.scope(), run, receipt.digest(), document(c, json(pending)));
            audit(c, verified.actor(), "python.execution.admitted", execution);
            return null;
        });
        if (prior != null) return prior;
        try {
            JsonNode result = grant.fileAccess() ? node.executeWithFiles(spec)
                    : JSON.createObjectNode().put("output", node.execute(spec));
            if (!result.path("output").isTextual() || result.get("output").textValue()
                    .getBytes(StandardCharsets.UTF_8).length > spec.get("maxOutputBytes").intValue())
                throw fail(502, "PYTHON_OUTPUT_LIMIT");
            var response = JSON.createObjectNode().put("operationId", run)
                    .put("output", result.get("output").textValue());
            if (grant.fileAccess()) response.set("artifacts",
                    files.save(owner, session, run, run, result.get("artifacts")));
            pending.put("status", "succeeded").put("sealed", resources.encrypt(json(response), receipt.aad()));
            resources.db.tx(c -> {
                if (update(c, """
                        UPDATE studio_biz_request_view SET response_json=?
                         WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                        """, document(c, json(pending)), receipt.actor(), receipt.scope(), run, receipt.digest()) != 1)
                    throw fail(409, "PYTHON_RECEIPT_MISSING");
                audit(c, grant.actor(), "python.execution.succeeded", execution);
                return null;
            });
            return response;
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(502, "PYTHON_EXECUTION_UNKNOWN");
        }
    }
}
