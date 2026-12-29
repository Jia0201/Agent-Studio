package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;

/** Admission and receipts only. Uploaded code runs exclusively on the isolated script node. */
final class SkillExecution {
    @FunctionalInterface
    interface Sandbox {
        String execute(JsonNode spec) throws Exception;
        default JsonNode program(JsonNode spec) throws Exception {
            return spec.has("attachments") ? executeWithFiles(spec) : JSON.createObjectNode().put("output", execute(spec));
        }
        default String preview(JsonNode spec) throws Exception { return execute(spec); }
        default JsonNode executeWithFiles(JsonNode spec) throws Exception {
            throw fail(503, "SESSION_FILES_DISABLED");
        }
    }

    /** Raised only by a correlated, strictly validated pre-execution rejection. */
    static final class AtCapacity extends Exception {}

    /** Only a node-confirmed preview failure can end the attempt without an output. */
    static final class PreviewFailure extends Exception {
        PreviewFailure(String code) { super(code); }
        static boolean known(String code) {
            return "SKILL_PREVIEW_SCRIPT_FAILED".equals(code) || "SKILL_PREVIEW_TIMEOUT".equals(code);
        }
    }

    private final Resources resources;
    private final SkillPackagesApi packages;
    private final SkillScripts scripts;
    private final Sandbox sandbox;
    private SessionFiles files;

    void sessionFiles(SessionFiles files) { this.files = files; }

    SkillExecution(SkillPackagesApi packages, SkillScripts scripts, Sandbox sandbox) {
        this.resources = packages.resources;
        this.packages = packages;
        this.scripts = scripts;
        this.sandbox = sandbox;
    }

    static void validate(JsonNode request) throws Exception {
        fields(request, "tenantId", "workspaceId", "userId", "officialRuntimeSessionId",
                "memberKey", "resourceVersionId", "runId", "operationId", "input", "fileAccess");
        if (request.has("fileAccess") && !request.get("fileAccess").booleanValue())
            throw fail(400, "INVALID_FILE_ACCESS");
        for (String field : List.of("tenantId", "workspaceId", "userId", "officialRuntimeSessionId",
                "memberKey", "resourceVersionId", "runId", "operationId"))
            if (!required(request, field, 128).equals(request.path(field).asText()))
                throw fail(400, "INVALID_SKILL_EXECUTION");
        String operation = request.path("operationId").asText();
        if (!RequestFields.uuid(operation).equals(operation) || !request.path("input").isObject())
            throw fail(400, "INVALID_SKILL_EXECUTION");
        validateInput(request.path("input"));
    }

    static void validateInput(JsonNode input) throws Exception {
        ConfigurationSecrets.check(input);
        if (JSON.writeValueAsBytes(input).length > 65536)
            throw fail(413, "SKILL_INPUT_TOO_LARGE");
    }

    record Grant(Accounts.Actor owner, JsonNode skill, JsonNode policy) {}

    private Grant authorize(Connection c, JsonNode request, boolean lock, ManagedTurn.Key nativeKey)
            throws Exception {
        String tenant = request.path("tenantId").asText(), space = request.path("workspaceId").asText();
        String user = request.path("userId").asText();
        String session = request.path("officialRuntimeSessionId").asText();
        if (nativeKey == null && !scripts.mode.scopedId(session)) throw fail(403, "SKILL_SESSION_FORBIDDEN");
        var current = one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?", user, space, tenant);
        if (current == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        var owner = Accounts.actor(current, "");
        ManagedTurn.Session origin = null;
        if (nativeKey != null) {
            origin = ManagedTurn.session(c, scripts.mode, owner.principal(), session, lock);
            var turn = ManagedTurn.active(c, owner.principal(), origin, nativeKey, request.get("runId").asText(), lock);
            if (turn.fileAccess() != request.has("fileAccess")) throw fail(403, "SKILL_SESSION_FORBIDDEN");
        }
        // A grant to chat with someone else's published agent conveys no script authority.
        var links = rows(c, """
                SELECT s.session_id,s.official_session_id,b.resource_id,b.resource_revision,cv.definition_json
                  FROM studio_agent_session_view s
                  JOIN studio_agent_config a ON a.tenant_id=s.tenant_id
                   AND a.space_id=s.workspace_id AND a.agent_id=s.agent_id
                   AND a.revision=s.configuration_revision AND a.created_by=s.user_id
                  JOIN studio_agent_config_view cv ON cv.tenant_id=s.tenant_id AND cv.workspace_id=s.workspace_id
                   AND cv.agent_id=s.agent_id AND cv.revision=s.configuration_revision
                  JOIN studio_agent_binding b ON b.tenant_id=s.tenant_id
                   AND b.space_id=s.workspace_id AND b.agent_id=s.agent_id
                   AND b.revision=s.configuration_revision AND b.binding_type='skills'
                   AND b.member_key=a.entry_member_key
                  JOIN studio_agent_member m ON m.tenant_id=b.tenant_id AND m.space_id=b.space_id
                   AND m.agent_id=b.agent_id AND m.revision=b.revision AND m.member_key=b.member_key
                   AND m.is_entry=TRUE
                  JOIN studio_res_version_view v ON v.resource_id=b.resource_id
                   AND v.revision=b.resource_revision
                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=?
                   AND s.official_runtime_session_id=? AND b.member_key=? AND v.id=?
                   AND (?=1 OR NOT EXISTS (SELECT 1 FROM studio_agent_member other_member
                     WHERE other_member.tenant_id=b.tenant_id AND other_member.space_id=b.space_id
                       AND other_member.agent_id=b.agent_id AND other_member.revision=b.revision
                       AND other_member.member_key<>b.member_key))
                 LIMIT 2
                """ + (lock ? " FOR UPDATE" : ""), tenant, space, user, session,
                request.path("memberKey").asText(), request.path("resourceVersionId").asText(),
                origin == null ? 0 : 1);
        if (links.size() != 1 || !(origin == null
                ? session.equals(text(links.get(0), "official_session_id"))
                : origin.id().equals(text(links.get(0), "session_id"))))
            throw fail(403, "SKILL_SESSION_FORBIDDEN");
        var link = links.get(0);
        if (!JSON.readTree(text(link, "definition_json")).at("/sandbox/skills").asBoolean(true))
            throw fail(403, "SKILL_SCRIPT_NOT_APPROVED");
        var skill = resources.get(c, owner, "agent-resource", text(link, "resource_id"),
                RequestFields.revision(text(link, "resource_revision")), lock);
        if (!skill.path("versionId").equals(request.path("resourceVersionId")))
            throw fail(403, "SKILL_VERSION_FORBIDDEN");
        return new Grant(owner, skill, skill.at("/manifest/workspaceArchiveHash").isTextual()
                ? scripts.selectedPolicy(owner.principal(), skill, request.path("input"))
                : scripts.policy(owner.principal(), skill));
    }

    record Receipt(String actor, String scope, String operation, String digest) {
        static Receipt of(Accounts.Actor owner, JsonNode request) throws Exception {
            return new Receipt(owner.userId(),
                    Passwords.digest("skill-execution/" + owner.tenantId() + "/" + owner.spaceId()),
                    request.path("operationId").asText(),
                    Passwords.digest(json(JSON.convertValue(request, Object.class))));
        }

        String aad() {
            return "skill-execution/" + actor + "/" + scope + "/" + operation + "/" + digest;
        }

        Saved prior(Connection c, boolean lock) throws Exception {
            var saved = lookup(c, actor, scope, operation, lock);
            if (saved != null && !equals(saved.receipt())) throw fail(409, "IDEMPOTENCY_CONFLICT");
            return saved;
        }

        // Caller holds the write context and the receipt lock. Replace only a confirmed non-start.
        void reserve(Connection c, Saved prior, JsonNode pending) throws Exception {
            if (prior == null) {
                update(c, """
                        INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                        VALUES (?,?,?,?,?)
                        """, actor, scope, operation, digest, Jdbc.document(c, json(pending)));
                return;
            }
            if (!equals(prior.receipt()) || !prior.notStarted()) throw fail(409, "IDEMPOTENCY_CONFLICT");
            replace(c, pending);
        }

        void replace(Connection c, JsonNode body) throws Exception {
            if (update(c, """
                    UPDATE studio_biz_request_view SET response_json=?
                     WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                    """, Jdbc.document(c, json(body)), actor, scope, operation, digest) != 1)
                throw fail(409, "SKILL_RECEIPT_MISSING");
        }
    }

    record Saved(Receipt receipt, JsonNode body) {
        boolean notStarted() {
            return "not_started".equals(body.path("status").textValue());
        }
    }

    static Saved lookup(Connection c, String actor, String scope, String operation, boolean lock)
            throws Exception {
        var prior = one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                 WHERE actor_id=? AND scope_id=? AND request_key=?
                """ + (lock ? " FOR UPDATE" : ""), actor, scope, operation);
        if (prior == null) return null;
        return new Saved(new Receipt(actor, scope, operation, text(prior, "digest")),
                JSON.readTree(text(prior, "response_json")));
    }

    String output(Saved prior) throws Exception {
        if (prior.notStarted()) throw new InternalSkillAccess.Busy();
        var saved = prior.body();
        if ("preview_failed".equals(saved.path("status").textValue())
                && PreviewFailure.known(saved.path("error").textValue()))
            throw fail(422, saved.path("error").textValue());
        if (!"succeeded".equals(saved.path("status").textValue()) || !saved.has("encryptedOutput"))
            throw fail(409, "SKILL_EXECUTION_UNKNOWN");
        return resources.decrypt(saved.path("encryptedOutput").asText(), prior.receipt().aad());
    }

    private String reserve(Connection c, Grant grant, Receipt receipt, ObjectNode pending,
            Jdbc.Work<Grant> recheck) throws Exception {
        resources.writeContext(c, grant.owner());
        var checked = recheck.run(c);
        if (!checked.skill().path("contentHash").equals(grant.skill().path("contentHash")))
            throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
        var prior = receipt.prior(c, true);
        if (prior != null && !prior.notStarted()) return output(prior);
        // Commit before contacting the node. A crash or timeout leaves a non-retryable receipt.
        receipt.reserve(c, prior, pending);
        audit(c, checked.owner(), "skill.execution.admitted", pending.path("executionId").asText());
        return null;
    }

    JsonNode executeResult(JsonNode request) throws Exception {
        return executeResult(request, null);
    }

    JsonNode executeManaged(JsonNode request) throws Exception {
        return executeResult(request, ManagedTurn.Key.from(request));
    }

    private JsonNode executeResult(JsonNode request, ManagedTurn.Key nativeKey) throws Exception {
        var result = JSON.createObjectNode().put("output", execute(request, nativeKey));
        if (request.has("fileAccess")) {
            var grant = resources.db.read(c -> authorize(c, request, false, nativeKey));
            var key = Receipt.of(grant.owner(), request);
            var saved = resources.db.read(c -> lookup(c, key.actor(), key.scope(), key.operation(), false));
            if (saved == null || !key.equals(saved.receipt()) || !saved.body().path("artifacts").isArray())
                throw fail(409, "SKILL_EXECUTION_UNKNOWN");
            result.set("artifacts", saved.body().get("artifacts"));
        }
        return result;
    }

    String execute(JsonNode request) throws Exception {
        return execute(request, null);
    }

    private String execute(JsonNode request, ManagedTurn.Key nativeKey) throws Exception {
        if (nativeKey == null) validate(request);
        else validate(((ObjectNode) request.deepCopy()).without("requestKey"));
        var grant = resources.db.read(c -> authorize(c, request, false, nativeKey));
        var receipt = Receipt.of(grant.owner(), request);
        var prior = resources.db.read(c -> receipt.prior(c, false));
        if (prior != null && !prior.notStarted()) return output(prior);
        JsonNode archive;
        ObjectNode command = request.deepCopy();
        if (grant.skill().at("/manifest/workspaceArchiveHash").isTextual()) {
            var files = SkillArchives.WORKSPACE.read(resources.db, packages.blobs,
                    grant.owner().principal(), grant.skill());
            if (!SkillWorkspaceFiles.index(files).equals(grant.skill().at("/manifest/files")))
                throw fail(409, "SKILL_FILE_INDEX_MISMATCH");
            archive = JSON.createObjectNode().put("entrypoint", request.at("/input/path").asText())
                    .put("packageHash", SkillPackagesApi.packageHash(files))
                    .set("files", SkillArchives.PACKAGE.portable(files));
            command.set("input", request.at("/input/input"));
        } else {
            archive = packages.get(grant.owner(), request.path("resourceVersionId").asText());
            if (!archive.path("contentHash").equals(grant.skill().path("contentHash")))
                throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
        }
        var pending = JSON.createObjectNode();
        pending.set("officialRuntimeSessionId", request.get("officialRuntimeSessionId"));
        return dispatch(command, grant, archive, receipt, pending, false,
                c -> authorize(c, request, true, nativeKey), nativeKey);
    }

    /** A caller must provide its own authorizer for the locked, pre-dispatch recheck. */
    String dispatch(JsonNode request, Grant grant, JsonNode archive, Receipt receipt,
            ObjectNode pending, Jdbc.Work<Grant> recheck) throws Exception {
        return dispatch(request, grant, archive, receipt, pending, false, recheck);
    }

    String dispatch(JsonNode request, Grant grant, JsonNode archive, Receipt receipt,
            ObjectNode pending, boolean preview, Jdbc.Work<Grant> recheck) throws Exception {
        return dispatch(request, grant, archive, receipt, pending, preview, recheck, null);
    }

    private String dispatch(JsonNode request, Grant grant, JsonNode archive, Receipt receipt,
            ObjectNode pending, boolean preview, Jdbc.Work<Grant> recheck, ManagedTurn.Key nativeKey) throws Exception {
        String execution = id();
        var spec = spec(request, execution, grant, archive);
        boolean transfer = request.has("fileAccess");
        String session = request.path("officialRuntimeSessionId").asText();
        if (transfer) {
            if (preview) throw fail(400, "INVALID_FILE_ACCESS");
            if (files == null || !files.scriptFiles() || !spec.get("runId").equals(request.get("runId")))
                throw fail(409, "SESSION_FILES_DISABLED");
            spec.put("collectArtifacts", true).set("attachments",
                    files.inputs(grant.owner().principal(), session, spec.get("runId").asText(), nativeKey));
        }
        pending.put("status", "unknown");
        for (String field : List.of("executionId", "runId", "operationId", "tenantId", "workspaceId",
                "memberKey", "resourceVersionId", "packageHash", "environmentVersionId"))
            pending.set(field, spec.get(field));
        String prior = resources.db.tx(c -> reserve(c, grant, receipt, pending, recheck));
        if (prior != null) return prior;
        try {
            JsonNode result = transfer ? sandbox.executeWithFiles(spec) : null;
            String output = transfer ? result.get("output").textValue()
                    : preview ? sandbox.preview(spec) : sandbox.execute(spec);
            if (output.getBytes(StandardCharsets.UTF_8).length > grant.policy().path("maxOutputBytes").asInt())
                throw fail(502, "SKILL_OUTPUT_LIMIT_EXCEEDED");
            if (transfer) pending.set("artifacts", files.save(grant.owner().principal(), session,
                    spec.get("runId").asText(), receipt.operation(), result.path("artifacts"), nativeKey));
            var saved = pending.put("status", "succeeded")
                    .put("encryptedOutput", resources.encrypt(output, receipt.aad()));
            complete(grant, receipt, saved, "skill.execution.succeeded");
            return output;
        } catch (AtCapacity busy) {
            complete(grant, receipt, pending.put("status", "not_started"), "skill.execution.busy");
            throw new InternalSkillAccess.Busy();
        } catch (PreviewFailure confirmed) {
            if (!preview || !PreviewFailure.known(confirmed.getMessage()))
                throw fail(502, "SKILL_EXECUTION_UNKNOWN");
            var failed = pending.put("status", "preview_failed").put("error", confirmed.getMessage());
            complete(grant, receipt, failed, "skill.execution.preview_failed");
            throw fail(422, confirmed.getMessage());
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(502, "SKILL_EXECUTION_UNKNOWN");
        }
    }

    private void complete(Grant grant, Receipt receipt, ObjectNode saved, String action) {
        try {
            resources.db.tx(c -> {
                receipt.replace(c, saved);
                audit(c, grant.owner(), action, saved.path("executionId").asText());
                return null;
            });
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(502, "SKILL_EXECUTION_UNKNOWN");
        }
    }

    private static ObjectNode spec(JsonNode request, String execution, Grant grant, JsonNode archive) {
        String run = request.path("runId").asText();
        if (!run.matches("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"))
            run = UUID.nameUUIDFromBytes(("studio-run/" + run).getBytes(StandardCharsets.UTF_8)).toString();
        var spec = JSON.createObjectNode().put("schemaVersion", "skill-sandbox/0.1.0")
                .put("executionId", execution).put("leaseEpoch", 1).put("runId", run)
                .put("tenantId", grant.owner().tenantId()).put("workspaceId", grant.owner().spaceId())
                .put("ownerUserId", grant.owner().userId())
                .put("environmentVersionId", grant.policy().path("id").asText());
        for (String field : List.of("memberKey", "operationId", "resourceVersionId", "input"))
            spec.set(field, request.get(field));
        for (String field : List.of("files", "packageHash", "entrypoint"))
            spec.set(field, archive.get(field));
        for (String field : List.of("image", "timeoutSeconds", "maxOutputBytes", "network"))
            spec.set(field, grant.policy().get(field));
        return spec;
    }
}
