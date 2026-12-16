package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

/**
 * Versioned instruction resources; changing the current revision never rewrites an existing pin.
 */
public final class RuntimeResourcesApi {
    final Resources resources;

    public RuntimeResourcesApi(Resources resources) {
        this.resources = resources;
    }

    JsonNode detail(Accounts.Actor actor, String id, Long revision) throws Exception {
        RequestFields.uuid(id);
        return resources.db.read(
                c ->
                        Resources.publicView(
                                "agent-resource",
                                resources.get(c, actor, "agent-resource", id, revision, false)));
    }

    public JsonNode update(Accounts.Actor actor, String id, JsonNode input) throws Exception {
        RequestFields.uuid(id);
        fields(input, "name", "manifest", "expectedRevision");
        if (!input.path("expectedRevision").isIntegralNumber()
                || !input.path("expectedRevision").canConvertToLong()
                || input.path("expectedRevision").asLong() < 1)
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, actor);
                    var old = resources.get(c, actor, "agent-resource", id, null, true);
                    if (old.path("type").asText().equals("memory")) {
                        JsonNode manifest =
                                input.has("manifest")
                                        ? input.get("manifest")
                                        : old.path("manifest");
                        fields(manifest, "applicationId", "memberKey", "text");
                        if (!manifest.path("applicationId")
                                        .equals(old.at("/manifest/applicationId"))
                                || !manifest.path("memberKey")
                                        .equals(old.at("/manifest/memberKey")))
                            throw fail(409, "MEMORY_BINDING_IMMUTABLE");
                        if (!manifest.path("text").isTextual()
                                || manifest.path("text").asText().length() > 50000)
                            throw fail(400, "INVALID_MEMORY");
                        ObjectNode body = old.deepCopy();
                        Resources.strip(body);
                        body.set("manifest", manifest.deepCopy());
                        if (input.has("name")) body.put("name", required(input, "name", 120));
                        return Resources.publicView(
                                "agent-resource",
                                resources.save(
                                        c,
                                        actor,
                                        "agent-resource",
                                        id,
                                        body,
                                        input.path("expectedRevision").asLong()));
                    }
                    if (!old.path("type").asText().equals("skill")
                            || !old.path("manifest")
                                    .path("executionMode")
                                    .asText()
                                    .equals("instruction_only"))
                        throw fail(409, "RESOURCE_UPDATE_UNSUPPORTED");
                    ObjectNode body =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("type", "skill")
                                    .put(
                                            "name",
                                            input.has("name")
                                                    ? required(input, "name", 120)
                                                    : old.path("name").asText())
                                    .put("executionMode", "instruction_only")
                                    .put("scriptsDeclared", false)
                                    .put("readOnly", false);
                    JsonNode manifest =
                            input.has("manifest") ? input.get("manifest") : old.path("manifest");
                    instruction(manifest);
                    body.set("manifest", manifest.deepCopy());
                    return Resources.publicView(
                            "agent-resource",
                            resources.save(
                                    c,
                                    actor,
                                    "agent-resource",
                                    id,
                                    body,
                                    input.path("expectedRevision").asLong()));
                });
    }

    static void instruction(JsonNode m) {
        fields(m, "name", "description", "instructions", "executionMode", "scriptsDeclared");
        if (!required(m, "name", 80).matches("[a-zA-Z][a-zA-Z0-9_-]{0,79}")
                || !m.path("executionMode").asText().equals("instruction_only")
                || !m.path("scriptsDeclared").isBoolean()
                || m.path("scriptsDeclared").asBoolean()) throw fail(400, "INVALID_SKILL");
        if (m.has("description")
                && (!m.path("description").isTextual()
                        || m.path("description").asText().length() > 500))
            throw fail(400, "INVALID_SKILL_DESCRIPTION");
        if (!m.path("instructions").isTextual()
                || m.path("instructions").asText().isBlank()
                || m.path("instructions").asText().length() > 50000)
            throw fail(400, "INVALID_SKILL_INSTRUCTIONS");
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String[] p = x.getRequestURI().getPath().split("/");
        if (p.length < 4 || !p[1].equals("api") || !p[2].equals("agent-resources")) return null;
        String id = RequestFields.uuid(p[3]);
        String method = x.getRequestMethod();
        if (p.length == 4 && method.equals("GET")) return HttpApi.ok(detail(actor, id, null));
        if (p.length == 4 && method.equals("PATCH"))
            return HttpApi.ok(update(actor, id, HttpApi.body(x)));
        if (p.length == 5 && p[4].equals("versions") && method.equals("GET"))
            return HttpApi.ok(resources.versions(actor, "agent-resource", id));
        if (p.length == 6 && p[4].equals("versions") && method.equals("GET")) {
            if (!p[5].matches("[1-9][0-9]{0,8}")) throw fail(400, "INVALID_REVISION");
            return HttpApi.ok(detail(actor, id, Long.parseLong(p[5])));
        }
        throw fail(405, "METHOD_NOT_ALLOWED");
    }
}
