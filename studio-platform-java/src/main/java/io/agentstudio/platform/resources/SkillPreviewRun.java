package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;

import java.sql.Connection;
import java.util.concurrent.Semaphore;

/** Run an in-memory snapshot. Only the execution receipt survives the request. */
final class SkillPreviewRun {
    private static final ContractValidator REQUEST =
            new ContractValidator("skill-sandbox-preview.v1.schema.json");
    private static final String MEMBER = "skill-draft-preview";
    private final SkillWorkspaceApi workspace;
    private final SkillScripts scripts;
    private final SkillExecution execution;
    private final Semaphore slots;

    SkillPreviewRun(SkillWorkspaceApi workspace, SkillScripts scripts, SkillExecution execution,
            Semaphore slots) {
        this.workspace = workspace;
        this.scripts = scripts;
        this.execution = execution;
        this.slots = slots;
    }

    private static String scope(Accounts.Actor owner) {
        return Passwords.digest("skill-sandbox-preview/" + owner.tenantId() + "/" + owner.spaceId());
    }

    private SkillExecution.Grant authorize(Connection c, Accounts.Actor owner, JsonNode doc)
            throws Exception {
        workspace.access(c, owner);
        var policy = scripts.draftPolicy(owner.principal(), doc.path("policyVersionId").textValue());
        var snapshot = JSON.createObjectNode().put("contentHash", SkillWorkspaceApi.digest(doc));
        return new SkillExecution.Grant(owner, snapshot, policy);
    }

    private JsonNode find(Accounts.Actor owner, String key, String digest) throws Exception {
        return workspace.resources.db.read(c -> {
            workspace.access(c, owner);
            var prior = SkillExecution.lookup(c, owner.userId(), scope(owner), key, false);
            if (prior == null) return null;
            var saved = prior.body();
            var policy = scripts.draftPolicy(owner.principal(), saved.path("environmentVersionId").textValue());
            if (!owner.tenantId().equals(saved.path("tenantId").textValue())
                    || !owner.spaceId().equals(saved.path("workspaceId").textValue())
                    || !MEMBER.equals(saved.path("memberKey").textValue())
                    || !key.equals(saved.path("operationId").textValue())
                    || !SkillScripts.digest(policy).equals(saved.path("policyDigest").textValue()))
                throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
            if (digest != null && !digest.equals(prior.receipt().digest()))
                throw fail(409, "IDEMPOTENCY_CONFLICT");
            if (digest != null && prior.notStarted()) return null;
            return SkillSandboxRun.response(key, saved, execution.output(prior));
        });
    }

    JsonNode result(Accounts.Actor owner, String key) throws Exception {
        SkillSandboxRun.operation(key);
        var prior = find(owner, key, null);
        if (prior == null) throw fail(404, "SKILL_RECEIPT_MISSING");
        return prior;
    }

    JsonNode run(Accounts.Actor owner, String key, JsonNode request) throws Exception {
        SkillSandboxRun.operation(key);
        if (request.at("/document/entrypoint").asText().isBlank())
            throw fail(422, "SKILL_SCRIPT_REQUIRED");
        if (request.at("/document").has("skillType")) {
            ObjectNode clean = request.deepCopy();
            var old = ((ObjectNode) clean.get("document")).remove("skillType");
            if (!java.util.Set.of("instruction", "script").contains(old.asText()))
                throw fail(400, "INVALID_SKILL_SANDBOX_REQUEST");
            request = clean;
        }
        if (!REQUEST.valid(request)) throw fail(400, "INVALID_SKILL_SANDBOX_REQUEST");
        var input = request.get("input");
        SkillExecution.validateInput(input);
        var doc = SkillWorkspaceApi.document(request.path("document"));
        var grant = workspace.resources.db.read(c -> authorize(c, owner, doc));
        String digest = grant.skill().path("contentHash").asText();
        String policyDigest = SkillScripts.digest(grant.policy());
        var receipt = new SkillExecution.Receipt(owner.userId(), scope(owner), key,
                Passwords.digest(policyDigest + "/" + digest + "/" + json(JSON.convertValue(input, Object.class))));
        var prior = find(owner, key, receipt.digest());
        if (prior != null) return prior;
        if (!slots.tryAcquire()) throw fail(503, "SKILL_EXECUTION_BUSY");
        try {
            if (!workspace.checks.validate(doc, digest).path("valid").asBoolean())
                throw fail(422, "SKILL_VALIDATION_FAILED");
            var files = doc.withArray("files");
            var archive = JSON.createObjectNode().put("entrypoint", doc.path("entrypoint").asText())
                    .put("packageHash", SkillPackagesApi.packageHash(files));
            archive.set("files", SkillArchives.PACKAGE.portable(files));
            // The node requires a UUID for the snapshot. It is never registered as a resource.
            var command = JSON.createObjectNode().put("memberKey", MEMBER).put("resourceVersionId", id())
                    .put("operationId", key).put("runId", id());
            command.set("input", input);
            var pending = JSON.createObjectNode().put("contentDigest", digest).put("policyDigest", policyDigest);
            String output = execution.dispatch(command, grant, archive, receipt, pending, true,
                    c -> authorize(c, owner, doc));
            return SkillSandboxRun.response(key, pending, output);
        } finally {
            slots.release();
        }
    }
}
