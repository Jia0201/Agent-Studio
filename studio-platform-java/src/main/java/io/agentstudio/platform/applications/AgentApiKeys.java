package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import java.time.Instant;
import java.util.*;

/** External consumption grants. Never accepts a client-selected user or administrator identity. */
public final class AgentApiKeys {
    final Resources resources;

    public AgentApiKeys(Resources resources) {
        this.resources = resources;
    }

    public Object options(Accounts.Actor a) throws Exception {
        return resources.db.read(
                c ->
                        Map.of(
                                "items",
                                rows(
                                                c,
                                                "SELECT a.agent_id AS id,r.definition_json FROM"
                                                    + " studio_agent_app_view a JOIN"
                                                    + " studio_agent_config_view r ON"
                                                    + " a.tenant_id=r.tenant_id AND"
                                                    + " a.workspace_id=r.workspace_id AND"
                                                    + " a.agent_id=r.agent_id AND"
                                                    + " a.current_revision=r.revision WHERE"
                                                    + " a.tenant_id=? AND a.workspace_id=? AND"
                                                    + " a.created_by=? ORDER BY a.agent_id",
                                                a.tenantId(),
                                                a.spaceId(),
                                                a.userId())
                                        .stream()
                                        .map(
                                                row -> {
                                                    try {
                                                        return Map.of(
                                                                "id",
                                                                text(row, "id"),
                                                                "name",
                                                                ConfigurationStore.JSON
                                                                        .readTree(
                                                                                text(
                                                                                        row,
                                                                                        "definition_json"))
                                                                        .path("name")
                                                                        .asText());
                                                    } catch (Exception e) {
                                                        throw new IllegalStateException(
                                                                "Invalid stored configuration");
                                                    }
                                                })
                                        .toList()));
    }

    public Object list(Accounts.Actor a) throws Exception {
        return Map.of("items", resources.list(a, "api-key"));
    }

    public Object create(Accounts.Actor a, JsonNode input) throws Exception {
        fields(input, "name", "applicationIds", "expiresInDays");
        String name = required(input, "name", 80);
        if (!input.path("expiresInDays").isIntegralNumber()
                || !Set.of(7, 30, 90, 365).contains(input.path("expiresInDays").asInt()))
            throw fail(400, "INVALID_KEY_EXPIRY");
        JsonNode apps = input.path("applicationIds");
        if (!apps.isArray() || apps.isEmpty() || apps.size() > 100)
            throw fail(400, "APPLICATION_REQUIRED");
        Set<String> unique = new HashSet<>();
        for (var id : apps)
            if (!id.isTextual() || !unique.add(id.asText()) || id.asText().length() > 64)
                throw fail(400, "INVALID_APPLICATION_IDS");
        return resources.db.tx(
                c -> {
                    for (String id : unique)
                        if (one(
                                        c,
                                        "SELECT agent_id FROM studio_agent_app_view WHERE tenant_id=? AND"
                                            + " workspace_id=? AND created_by=? AND agent_id=?",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        id)
                                == null) throw fail(404, "AGENT_NOT_FOUND");
                    String secret = Passwords.token();
                    var body =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("secretHash", Passwords.digest(secret))
                                    .put("mask", "••••")
                                    .put(
                                            "expiresAt",
                                            Instant.now()
                                                    .plusSeconds(
                                                            input.path("expiresInDays").asLong()
                                                                    * 86400)
                                                    .toString());
                    body.set("applicationIds", apps);
                    body.putNull("revokedAt").putNull("lastUsedAt");
                    var saved = resources.save(c, a, "api-key", null, body, null);
                    var response = (ObjectNode) Resources.publicView("api-key", saved);
                    response.put("secret", "asv2_" + saved.path("id").asText() + "_" + secret);
                    return response;
                });
    }

    public Object revoke(Accounts.Actor a, String id) throws Exception {
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var body = (ObjectNode) resources.get(c, a, "api-key", id, null, true);
                    if (!body.path("revokedAt").isNull())
                        return Resources.publicView("api-key", body);
                    Resources.strip(body);
                    body.put("revokedAt", Instant.now().toString());
                    return Resources.publicView(
                            "api-key", resources.save(c, a, "api-key", id, body, null));
                });
    }

    public record Consumer(String tenantId, String spaceId, String userId, String keyId) {}

    public Consumer authorize(String token, String space, String application) throws Exception {
        if (token == null || !token.matches("asv2_[a-f0-9-]{36}_[a-f0-9]{64}"))
            throw fail(401, "INVALID_API_KEY");
        String id = token.substring(5, 41), secret = token.substring(42);
        return resources.db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT r.tenant_id,r.space_id,r.owner_id,v.body_json FROM"
                                        + " studio_res_item_view r JOIN studio_res_version_view v"
                                        + " ON v.resource_id=r.id AND v.revision=r.revision WHERE"
                                        + " r.id=? AND r.kind='api-key' AND r.deleted=FALSE",
                                    id);
                    if (row == null) throw fail(401, "INVALID_API_KEY");
                    var body = ConfigurationStore.JSON.readTree(text(row, "body_json"));
                    if (!java.security.MessageDigest.isEqual(
                                    Passwords.digest(secret)
                                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                                    body.path("secretHash")
                                            .asText()
                                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                            || !body.path("revokedAt").isNull()
                            || !Instant.parse(body.path("expiresAt").asText())
                                    .isAfter(Instant.now())) throw fail(401, "INVALID_API_KEY");
                    boolean allowed = false;
                    for (var app : body.path("applicationIds"))
                        if (app.asText().equals(application)) allowed = true;
                    if (!allowed
                            || !text(row, "space_id").equals(space)
                            || one(
                                            c,
                                            Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                                            text(row, "owner_id"),
                                            space, text(row, "tenant_id"))
                                    == null) throw fail(403, "API_KEY_SCOPE_DENIED");
                    return new Consumer(text(row, "tenant_id"), space, text(row, "owner_id"), id);
                });
    }
}
