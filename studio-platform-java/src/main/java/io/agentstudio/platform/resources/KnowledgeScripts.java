package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.util.concurrent.Semaphore;

/**
 * Knowledge analysis may invoke an approved private Python package, never a path or inline code.
 */
public final class KnowledgeScripts {
    private final SkillPackagesApi packages;
    private final SkillScripts policies;
    private final SkillExecution execution;
    private final Semaphore slots;

    KnowledgeScripts(
            SkillPackagesApi packages,
            SkillScripts policies,
            SkillExecution execution,
            Semaphore slots) {
        this.packages = packages;
        this.policies = policies;
        this.execution = execution;
        this.slots = slots;
    }

    public ArrayNode list(Actor actor) throws Exception {
        var result = JSON.createArrayNode();
        for (var skill : packages.resources.list(actor, "agent-resource")) {
            if (policies.bindable(actor.principal(), skill)) {
                result.addObject()
                        .put("id", skill.path("id").asText())
                        .put("revision", skill.path("revision").asText())
                        .put(
                                "name",
                                skill.path("name").asText(skill.at("/manifest/name").asText()));
            }
        }
        return result;
    }

    private SkillExecution.Grant authorize(
            Connection c, Actor actor, JsonNode request, boolean lock) throws Exception {
        var skill =
                packages.resources.get(
                        c, actor, "agent-resource", request.path("skillId").asText(), null, lock);
        if (!request.path("revision").asText().equals(skill.path("revision").asText()))
            throw fail(409, "SKILL_VERSION_FORBIDDEN");
        return new SkillExecution.Grant(actor, skill, policies.policy(actor.principal(), skill));
    }

    public JsonNode run(
            Actor actor,
            String key,
            JsonNode request,
            JsonNode input,
            String documentVersion,
            Jdbc.Work<Void> recheck)
            throws Exception {
        if (!RequestFields.uuid(key).equals(key)) throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        SkillExecution.validateInput(input);
        if (!slots.tryAcquire()) throw fail(503, "SKILL_EXECUTION_BUSY");
        try {
            var grant = packages.resources.db.read(c -> authorize(c, actor, request, false));
            var resource = grant.skill();
            var version = resource.path("versionId").asText();
            var receipt =
                    new SkillExecution.Receipt(
                            actor.userId(),
                            Passwords.digest(
                                    "knowledge/analyze/"
                                            + actor.tenantId()
                                            + "/"
                                            + actor.spaceId()),
                            key,
                            Passwords.digest(
                                    documentVersion + "/" + version + "/" + json(request)));
            var pending = JSON.createObjectNode().put("documentVersionId", documentVersion);
            var command =
                    JSON.createObjectNode()
                            .put("operationId", key)
                            .put("memberKey", "knowledge-analysis")
                            .put("runId", id())
                            .put("resourceVersionId", version);
            command.set("input", input);
            var archive = packages.get(actor, version);
            if (!archive.path("contentHash").equals(resource.path("contentHash")))
                throw fail(409, "SKILL_RESOURCE_HASH_MISMATCH");
            var output =
                    execution.dispatch(
                            command,
                            grant,
                            archive,
                            receipt,
                            pending,
                            c -> {
                                recheck.run(c);
                                return authorize(c, actor, request, true);
                            });
            return JSON.createObjectNode().put("operationId", key).put("output", output);
        } finally {
            slots.release();
        }
    }
}
