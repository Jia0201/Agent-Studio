package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.validation.RequestFields;

/** The evaluation service cannot supply code, a package, sandbox policy or an executable path.
 * Only the owner's approved script matching the exact published snapshot can be tested. */
public final class EvaluationSkillRunner {
    private final SkillWorkspaceApi workspace;

    public EvaluationSkillRunner(SkillWorkspaceApi workspace) { this.workspace = workspace; }

    /** Resolve the immutable published package under the actor's own permissions. */
    public String verifyPublished(Actor actor, JsonNode pin) throws Exception {
        if (workspace == null) throw fail(503, "EVALUATION_SKILL_UNAVAILABLE");
        String id = RequestFields.uuid(pin.path("skill_id").asText());
        String version = pin.path("published_version").asText();
        String digest = pin.path("content_digest").asText();
        if (!id.equals(pin.path("skill_id").textValue()) || !version.matches("[1-9][0-9]{0,17}")
                || !digest.matches("[0-9a-f]{64}"))
            throw fail(422, "EVALUATION_SKILL_VERSION_REQUIRED");
        var published = workspace.history(actor, id, Long.parseLong(version));
        String versionId = published.path("versionId").asText();
        if (!id.equals(published.path("id").textValue()) || !version.equals(published.path("version").textValue())
                || !digest.equals(published.path("contentDigest").textValue()) || !published.path("readOnly").asBoolean()
                || versionId.isBlank())
            throw fail(409, "EVALUATION_SKILL_VERSION_CHANGED");
        return RequestFields.uuid(versionId);
    }

    public JsonNode run(Actor actor, JsonNode pin, String operationId, JsonNode input) throws Exception {
        if (workspace == null || workspace.sandbox == null) throw fail(503, "EVALUATION_SANDBOX_UNAVAILABLE");
        verifyPublished(actor, pin);
        String id = pin.path("skill_id").textValue();
        String digest = pin.path("content_digest").textValue();
        var draft = workspace.detail(actor, id);
        if (!digest.equals(draft.path("contentDigest").textValue())
                || "0".equals(draft.path("draftRevision").asText()))
            throw fail(409, "EVALUATION_SKILL_VERSION_CHANGED");
        var body = JSON.createObjectNode().put("expectedRevision", draft.path("draftRevision").asText())
                .put("contentDigest", digest);
        body.set("input", input);
        return workspace.sandbox.run(actor, id, operationId, body);
    }
}
