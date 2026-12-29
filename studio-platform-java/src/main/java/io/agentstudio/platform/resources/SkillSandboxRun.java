package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.util.concurrent.Semaphore;

/** An owner may test a saved, approved package without publishing it or starting an Agent session. */
final class SkillSandboxRun {
    private static final ContractValidator REQUEST =
            new ContractValidator("skill-sandbox-run.v1.schema.json");
    private final SkillWorkspaceApi workspace;
    private final SkillScripts scripts;
    private final SkillExecution execution;
    private final Semaphore slots;
    final SkillPreviewRun preview;

    SkillSandboxRun(SkillWorkspaceApi workspace, SkillScripts scripts, SkillExecution execution,
            Semaphore slots) {
        this.workspace = workspace;
        this.scripts = scripts;
        this.execution = execution;
        this.slots = slots;
        preview = new SkillPreviewRun(workspace, scripts, execution, slots);
    }

    private static String scope(Accounts.Actor owner, String skill) {
        return Passwords.digest("skill-draft-run/" + owner.tenantId() + "/" + owner.spaceId() + "/" + skill);
    }

    static void operation(String key) {
        if (!RequestFields.uuid(RequestFields.requestKey(key)).equals(key))
            throw fail(400, "INVALID_IDENTIFIER");
    }

    static void validate(JsonNode request) throws Exception {
        if (!REQUEST.valid(request)) throw fail(400, "INVALID_SKILL_SANDBOX_REQUEST");
        SkillExecution.validateInput(request.path("input"));
    }

    private SkillExecution.Grant authorize(Connection c, Accounts.Actor owner, String skill,
            JsonNode request, boolean lock, boolean historical) throws Exception {
        workspace.access(c, owner);
        long revision = RequestFields.expectedRevision(request);
        var draft = workspace.resources.get(c, owner, SkillWorkspaceApi.KIND,
                SkillWorkspaceApi.draftId(skill), historical ? revision : null, lock);
        if (!skill.equals(draft.path("skillId").textValue())
                || draft.path("revision").asLong() != revision)
            throw fail(409, "SKILL_DRAFT_VERSION_CONFLICT");
        SkillWorkspaceApi.expectDigest(draft, request);
        if (draft.path("entrypoint").asText().isBlank())
            throw fail(422, "SKILL_SCRIPT_REQUIRED");
        var body = (ObjectNode) draft.deepCopy();
        Resources.strip(body);
        if (!Passwords.digest(json(body)).equals(draft.path("contentHash").textValue()))
            throw fail(409, "SKILL_DRAFT_HASH_MISMATCH");
        String hash = SkillPackagesApi.packageHash(draft.path("files"));
        var policy = scripts.approvedPolicy(owner.principal(), draft, hash);
        return new SkillExecution.Grant(owner, draft, policy);
    }

    static JsonNode response(String key, JsonNode state, String output) {
        return JSON.createObjectNode().put("operationId", key).put("status", "succeeded")
                .put("contentDigest", state.path("contentDigest").asText())
                .put("packageHash", state.path("packageHash").asText()).put("output", output);
    }

    /** A lookup never talks to the node. Recheck ownership and approval of the original revision. */
    private JsonNode find(Accounts.Actor owner, String skill, String key, String digest)
            throws Exception {
        return workspace.resources.db.read(c -> {
            workspace.access(c, owner);
            var prior = SkillExecution.lookup(c, owner.userId(), scope(owner, skill), key, false);
            if (prior == null) return null;
            if (digest != null && !digest.equals(prior.receipt().digest()))
                throw fail(409, "IDEMPOTENCY_CONFLICT");
            var saved = prior.body();
            var grant = authorize(c, owner, skill, saved, false, true);
            if (!grant.skill().path("versionId").equals(saved.path("resourceVersionId"))
                    || !SkillScripts.digest(grant.policy()).equals(saved.path("policyDigest").textValue())
                    || !SkillPackagesApi.packageHash(grant.skill().path("files"))
                            .equals(saved.path("packageHash").textValue()))
                throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
            if (digest != null && prior.notStarted()) return null;
            return response(key, saved, execution.output(prior));
        });
    }

    JsonNode result(Accounts.Actor owner, String skill, String key) throws Exception {
        operation(key);
        var prior = find(owner, skill, key, null);
        if (prior == null) throw fail(404, "SKILL_RECEIPT_MISSING");
        return prior;
    }

    JsonNode run(Accounts.Actor owner, String skill, String key, JsonNode request) throws Exception {
        operation(key);
        validate(request);
        var receipt = new SkillExecution.Receipt(owner.userId(), scope(owner, skill), key,
                Passwords.digest(json(JSON.convertValue(request, Object.class))));
        var prior = find(owner, skill, key, receipt.digest());
        if (prior != null) return prior;
        if (!slots.tryAcquire()) throw fail(503, "SKILL_EXECUTION_BUSY");
        try {
            var grant = workspace.resources.db.read(c -> authorize(c, owner, skill, request, false, false));
            var draft = grant.skill();
            var files = SkillArchives.WORKSPACE.read(
                    workspace.resources.db, workspace.blobs, owner.principal(), draft);
            var doc = SkillWorkspaceApi.extract(draft);
            doc.set("files", files);
            String digest = SkillWorkspaceApi.digest(doc);
            if (!digest.equals(request.path("contentDigest").textValue()))
                throw fail(409, "SKILL_DRAFT_HASH_MISMATCH");
            if (!workspace.checks.validate(doc, digest).path("valid").asBoolean())
                throw fail(422, "SKILL_VALIDATION_FAILED");
            var archive = JSON.createObjectNode().put("entrypoint", doc.path("entrypoint").asText())
                    .put("packageHash", SkillPackagesApi.packageHash(files));
            archive.set("files", SkillArchives.PACKAGE.portable(files));
            var command = JSON.createObjectNode().put("memberKey", "skill-preview")
                    .put("resourceVersionId", draft.path("versionId").asText())
                    .put("operationId", key).put("runId", id());
            command.set("input", request.get("input"));
            var pending = JSON.createObjectNode().put("expectedRevision", draft.path("revision").asText())
                    .put("contentDigest", digest).put("policyDigest", SkillScripts.digest(grant.policy()));
            String output = execution.dispatch(command, grant, archive, receipt, pending,
                    c -> authorize(c, owner, skill, request, true, false));
            return response(key, pending, output);
        } finally {
            slots.release();
        }
    }
}
