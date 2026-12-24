package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.execution.BuilderRunRecords;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.resources.SkillBuilderProposal;
import io.agentstudio.platform.resources.SkillChangesPreview;
import io.agentstudio.platform.resources.SkillWorkspaceApi;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.util.function.Consumer;

/** A generation creates a candidate only. Saving, sandbox testing and publishing are separate. */
public final class SkillBuilderApi {
    private static final String ROOT = "/api/skill-builder/";
    private static final ContractValidator REQUEST =
            new ContractValidator("skill-builder.v1.schema.json");
    private final SkillWorkspaceApi skills;
    private final SkillBuilderModel model;

    public SkillBuilderApi(SkillWorkspaceApi skills, SkillBuilderModel model) {
        this.skills = skills;
        this.model = model;
    }

    /** The shared base instruction, without session-specific context or file permissions. */
    public static String systemPrompt() {
        return SkillBuilderProposal.PROMPT;
    }

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (!path.startsWith(ROOT)) return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (exchange.getRequestURI().getRawQuery() != null) throw fail(400, "INVALID_QUERY");
        String route = path.substring(ROOT.length());
        if (route.equals("generate")) {
            if (!exchange.getRequestMethod().equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
            var keys = exchange.getRequestHeaders().get("Idempotency-Key");
            if (keys == null || keys.size() != 1) throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
            String key = keys.get(0);
            var body = HttpApi.body(exchange, 4_300_000);
            if (HttpApi.acceptsEvents(exchange.getRequestHeaders()))
                return HttpApi.ok(BuilderEventStream.skill(actor.principal(),
                        (delta, progress, preview) -> generate(actor, key, body, delta, progress, preview)));
            return HttpApi.ok(generate(actor, key, body));
        }
        if (route.startsWith("requests/")) {
            if (!exchange.getRequestMethod().equals("GET")) throw fail(405, "METHOD_NOT_ALLOWED");
            return HttpApi.ok(result(actor, route.substring("requests/".length())));
        }
        throw fail(404, "SKILL_BUILDER_REQUEST_NOT_FOUND");
    }

    private record Request(String actor, String scope, String key) {
        static Request of(Accounts.Actor actor, String key) {
            if (!RequestFields.uuid(RequestFields.requestKey(key)).equals(key))
                throw fail(400, "INVALID_IDENTIFIER");
            return new Request(actor.userId(),
                    Passwords.digest("skill-builder/" + actor.tenantId() + "/" + actor.spaceId()),
                    key);
        }

        String aad(String digest) {
            return "skill-builder/" + actor + "/" + scope + "/" + key + "/" + digest;
        }
    }

    public JsonNode result(Accounts.Actor actor, String key) throws Exception {
        Request request = Request.of(actor, key);
        var receipt = read(actor, request, null);
        if (receipt == null) throw fail(404, "SKILL_BUILDER_REQUEST_NOT_FOUND");
        return receipt;
    }

    private JsonNode read(Accounts.Actor actor, Request request, String digest) throws Exception {
        return skills.resources.db.read(c -> {
            skills.access(c, actor);
            return replay(c, request, digest, false);
        });
    }

    private JsonNode replay(Connection c, Request request, String digest, boolean lock)
            throws Exception {
        var row = one(c, """
                SELECT digest,response_json FROM studio_biz_request_view
                 WHERE actor_id=? AND scope_id=? AND request_key=?
                """ + (lock ? " FOR UPDATE" : ""), request.actor(), request.scope(), request.key());
        if (row == null) return null;
        String original = text(row, "digest");
        if (digest != null && !digest.equals(original)) throw fail(409, "IDEMPOTENCY_CONFLICT");
        var saved = JSON.readTree(text(row, "response_json"));
        return switch (saved.path("status").asText()) {
            case "succeeded" -> JSON.readTree(skills.resources.decrypt(
                    saved.path("encrypted").asText(), request.aad(original)));
            case "failed" -> throw fail(saved.path("http").asInt(), saved.path("code").asText());
            default -> throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        };
    }

    private JsonNode reserve(Accounts.Actor actor, Request request, String digest) throws Exception {
        return skills.resources.db.tx(c -> {
            skills.resources.writeContext(c, actor);
            JsonNode prior = replay(c, request, digest, true);
            if (prior != null) return prior;
            update(c, """
                    INSERT INTO studio_biz_request_view (actor_id,scope_id,request_key,digest,response_json)
                    VALUES (?,?,?,?,?)
                    """, request.actor(), request.scope(), request.key(), digest,
                    document(c, json(JSON.createObjectNode().put("status", "pending"))));
            audit(c, actor, "skill.builder.admitted", request.key());
            return null;
        });
    }

    private void finish(Accounts.Actor actor, Request request, String digest, JsonNode saved)
            throws Exception {
        skills.resources.db.tx(c -> {
            if (update(c, """
                    UPDATE studio_biz_request_view SET response_json=?
                     WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                    """, document(c, json(saved)), request.actor(), request.scope(), request.key(),
                    digest) != 1) throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            audit(c, actor, "skill.builder." + saved.path("status").asText(), request.key());
            return null;
        });
    }

    public JsonNode generate(Accounts.Actor actor, String key, JsonNode body) throws Exception {
        return generate(actor, key, body, null, null, null);
    }

    private JsonNode generate(Accounts.Actor actor, String key, JsonNode body,
            Consumer<String> delta, Consumer<JsonNode> progress, Consumer<JsonNode> preview) throws Exception {
        Request request = Request.of(actor, key);
        if (!REQUEST.valid(body)) throw fail(400, "INVALID_SKILL_BUILDER_REQUEST");
        String digest = Passwords.digest(json(JSON.convertValue(body, Object.class)));
        JsonNode prior = read(actor, request, digest);
        if (prior != null) return prior;

        ObjectNode base = null;
        if (body.has("source")) {
            var source = body.get("source");
            var state = skills.detail(actor, source.path("id").asText());
            if (!state.path("contentDigest").equals(source.path("contentDigest")))
                throw fail(409, "SKILL_CONTENT_CHANGED");
            base = SkillWorkspaceApi.extract(state);
        }
        var proposal = SkillBuilderProposal.prepare(body, base);

        // Claim the request before contacting AgentScope. An interrupted delivery remains pending.
        prior = reserve(actor, request, digest);
        if (prior != null) return prior;
        try {
            var records = new BuilderRunRecords(progress);
            records.accepted(System.currentTimeMillis());
            records.context(body.path("materials").size(), proposal.fileCount());
            if (preview != null) records.skillPreview(new SkillChangesPreview(proposal, preview));
            var generation = model.createSkill(actor, body.get("deploymentId").asText(),
                    SkillBuilderProposal.PROMPT, proposal.context(),
                    RequestFields.versionId(actor, "skill-builder/" + key, body), key, SkillBuilderProposal.safePreview(delta), records);
            var exports = generation.observed() && records.canExport() ? JSON.createArrayNode() : null;
            ObjectNode answer = proposal.answer(generation.text(), key, exports);
            if (exports != null && !exports.isEmpty()) records.export(key, exports);
            if (generation.observed()) records.validated(answer);
            var saved = JSON.createObjectNode().put("status", "succeeded")
                    .put("encrypted", skills.resources.encrypt(json(answer), request.aad(digest)));
            finish(actor, request, digest, saved);
            return answer;
        } catch (Failure failure) {
            String code = failure.getMessage();
            if (code == null || !code.matches("[A-Z0-9_]{1,96}")
                    || code.equals("BUILDER_DELIVERY_RESULT_UNKNOWN"))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            finish(actor, request, digest, JSON.createObjectNode().put("status", "failed")
                    .put("http", failure.status).put("code", code));
            throw failure;
        } catch (Exception unknown) {
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        }
    }
}
