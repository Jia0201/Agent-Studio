package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.SkillBuilderStore;
import io.agentstudio.platform.persistence.SkillBuilderStore.Request;
import io.agentstudio.platform.persistence.SkillBuilderStore.Receipt;
import io.agentstudio.platform.resources.SkillBuilderProposal;
import io.agentstudio.platform.resources.SkillWorkspaceApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.function.Consumer;

/** Authorization, idempotent admission and candidate generation. Never saves or publishes a Skill. */
public final class SkillBuilderService {
    private static final ContractValidator REQUEST = new ContractValidator("skill-builder.v1.schema.json");
    private static final ContractValidator DECISION = new ContractValidator("skill-builder-decision.v1.schema.json");
    private static final ContractValidator EVIDENCE = new ContractValidator("skill-builder-evidence.v1.schema.json");
    private final SkillWorkspaceApi skills;
    private final SkillBuilderAgent agent;
    private final SkillBuilderStore store;

    public SkillBuilderService(SkillWorkspaceApi skills, SkillBuilderAgent agent, SkillBuilderStore store) {
        this.skills = skills;
        this.agent = agent;
        this.store = store;
    }

    private static Request request(Accounts.Actor actor, String key) {
        if (!RequestFields.uuid(RequestFields.requestKey(key)).equals(key))
            throw fail(400, "INVALID_IDENTIFIER");
        return new Request(actor, Passwords.digest("skill-builder/" + actor.tenantId() + "/" + actor.spaceId()), key);
    }

    private static String aad(Request request, String digest) {
        return "skill-builder/" + request.owner().userId() + "/" + request.scope() + "/" + request.key() + "/" + digest;
    }

    private static void verifyEvidence(JsonNode answer) {
        if (!EVIDENCE.valid(answer)) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
    }

    public JsonNode result(Accounts.Actor actor, String key) throws Exception {
        Request request = request(actor, key);
        var receipt = read(actor, request, null);
        if (receipt == null) throw fail(404, "SKILL_BUILDER_REQUEST_NOT_FOUND");
        return receipt;
    }

    private JsonNode read(Accounts.Actor actor, Request request, String digest) throws Exception {
        return replay(request, digest, store.read(request, c -> {
            skills.access(c, actor);
            return null;
        }));
    }

    private JsonNode replay(Request request, String digest, Receipt receipt) throws Exception {
        if (receipt == null) return null;
        String original = receipt.digest();
        if (digest != null && !digest.equals(original)) throw fail(409, "IDEMPOTENCY_CONFLICT");
        var saved = receipt.envelope();
        return switch (saved.path("status").asText()) {
            case "succeeded" -> {
                var answer = JSON.readTree(skills.resources.decrypt(saved.path("encrypted").asText(),
                        aad(request, original)));
                verifyEvidence(answer);
                yield answer;
            }
            case "failed" -> throw fail(saved.path("http").asInt(), saved.path("code").asText());
            default -> throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        };
    }

    private ObjectNode seal(Request request, String digest, JsonNode answer) throws Exception {
        verifyEvidence(answer);
        return JSON.createObjectNode().put("status", "succeeded")
                .put("encrypted", skills.resources.encrypt(json(answer), aad(request, digest)));
    }

    public JsonNode decide(Accounts.Actor actor, String key, JsonNode body) throws Exception {
        Request request = request(actor, key);
        if (!DECISION.valid(body)) throw fail(400, "INVALID_SKILL_BUILDER_DECISION");
        String action = body.path("action").textValue();
        boolean approve = action.equals("approve");
        String target = approve ? "approved" : "rejected";
        Receipt updated = store.decide(request, action, c -> {
            skills.resources.writeContext(c, actor);
            return null;
        }, prior -> {
            var answer = (ObjectNode) replay(request, null, prior);
            String state = answer.path("state").asText();
            if (target.equals(state)) return prior.envelope();
            if ("approved".equals(state) || "rejected".equals(state)) throw fail(409, "IDEMPOTENCY_CONFLICT");
            if (!"pending".equals(state) || !answer.path("pendingDocument").isObject())
                throw fail(409, "SKILL_BUILDER_NO_PENDING_CHANGE");
            var candidate = answer.remove("pendingDocument");
            if (approve) answer.set("document", candidate);
            answer.put("state", target);
            return seal(request, prior.digest(), answer);
        });
        return replay(request, null, updated);
    }

    public JsonNode generate(Accounts.Actor actor, String key, JsonNode body) throws Exception {
        return generate(actor, key, body, null, null, null);
    }

    JsonNode generate(Accounts.Actor actor, String key, JsonNode body,
            Consumer<String> delta, Consumer<JsonNode> progress, Consumer<JsonNode> preview) throws Exception {
        Request request = request(actor, key);
        long startedAt = System.currentTimeMillis();
        if (!REQUEST.valid(body)) throw fail(400, "INVALID_SKILL_BUILDER_REQUEST");
        String digest = Passwords.digest(json(JSON.convertValue(body, Object.class)));

        ObjectNode base = null;
        if (body.has("source")) {
            // Replay a completed optimization even if the saved source has changed since then.
            JsonNode prior = read(actor, request, digest);
            if (prior != null) return prior;
            var source = body.get("source");
            var state = skills.detail(actor, source.path("id").asText());
            if (!state.path("contentDigest").equals(source.path("contentDigest")))
                throw fail(409, "SKILL_CONTENT_CHANGED");
            base = SkillWorkspaceApi.extract(state);
        }
        var proposal = SkillBuilderProposal.prepare(body, base);

        // Claim the request before contacting the Agent execution gateway. An interrupted delivery remains pending.
        JsonNode prior = replay(request, digest, store.reserve(request, digest, c -> {
            skills.resources.writeContext(c, actor);
            return null;
        }));
        if (prior != null) return prior;
        try {
            var answer = agent.run(actor, key, body, proposal, delta, progress, preview);
            String mode = body.path("mode").textValue();
            if (mode != null) proposal.review(answer, mode);
            store.finish(request, digest, seal(request, digest, answer), mode, startedAt);
            return answer;
        } catch (Failure failure) {
            String code = failure.getMessage();
            if (code == null || !code.matches("[A-Z0-9_]{1,96}")
                    || code.equals("BUILDER_DELIVERY_RESULT_UNKNOWN"))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            store.finish(request, digest, JSON.createObjectNode().put("status", "failed")
                    .put("http", failure.status).put("code", code), null, startedAt);
            throw failure;
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        }
    }
}
