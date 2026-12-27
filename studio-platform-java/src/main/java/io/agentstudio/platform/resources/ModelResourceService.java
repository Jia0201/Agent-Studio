package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.parameters.ModelCatalogVision;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.parameters.PlaygroundParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.net.URI;
import java.sql.Connection;
import java.util.*;

/** Manages model providers, credentials, deployments, parameter settings and model options. */
final class ModelResourceService {
    static final List<String> MODEL_URL_SUFFIXES = List.of(
            "/chat/completions", "/responses", "/messages", "/images/generations", "/images/edits");

    private final Resources resources;

    ModelResourceService(Resources resources) {
        this.resources = resources;
    }

    static boolean sameOrigin(String first, String second) {
        var left = URI.create(first);
        var right = URI.create(second);
        return left.getScheme().equalsIgnoreCase(right.getScheme())
                && left.getHost().equalsIgnoreCase(right.getHost())
                && left.getPort() == right.getPort();
    }

    private static boolean sameChatRoute(JsonNode before, JsonNode after) {
        for (String field : List.of("adapter", "addressMode", "baseUrlOverride", "requestUrl")) {
            if (!before.path(field).equals(after.path(field))) return false;
        }
        return true;
    }

    JsonNode provider(Accounts.Actor a, String id, JsonNode input) throws Exception {
        resources.validate("provider", input);
        resources.modelEndpoint(input.path("baseUrl").asText());
        if (input.path("protocol").asText().equals("mock"))
            throw fail(400, "MOCK_PROTOCOL_DISABLED");
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    if (id != null) {
                        var old = resources.get(c, a, "provider", id, null, true);
                        if (!sameOrigin(old.path("baseUrl").asText(), input.path("baseUrl").asText()))
                            throw fail(409, "NEW_PROVIDER_REQUIRED");
                        if (!old.path("protocol").equals(input.path("protocol")))
                            throw fail(400, "PROTOCOL_IMMUTABLE");
                        if (old.has("catalogProviderId"))
                            throw fail(409, "CATALOG_CONNECTION_MANAGED");
                    }
                    var b = (ObjectNode) input.deepCopy();
                    b.put("origin", "custom");
                    return Resources.publicView("provider", resources.save(c, a, "provider", id, b, null));
                });
    }

    Object customConnection(Accounts.Actor a, JsonNode input) throws Exception {
        fields(input, "name", "protocol", "baseUrl", "credentialAlias", "apiKey");
        var p = ConfigurationStore.JSON.createObjectNode();
        for (String f : List.of("name", "protocol", "baseUrl")) p.set(f, input.path(f));
        resources.validate("provider", p);
        resources.modelEndpoint(p.path("baseUrl").asText());
        String alias = required(input, "credentialAlias", 80),
                secret = secret(input, "apiKey", 8192);
        CredentialProtection.validate("credential", secret, alias, p.path("name").asText(), p.path("baseUrl").asText());
        if (p.path("protocol").asText().equals("mock")) throw fail(400, "MOCK_PROTOCOL_DISABLED");
        return resources.db.tx(
                c -> {
                    p.put("origin", "custom");
                    var provider = resources.save(c, a, "provider", null, p, null);
                    var saved = resources.createCredential(c, a, provider.path("id").asText(), alias, secret);
                    return Map.of(
                            "providerId", provider.path("id").asText(),
                            "credentialId", saved.path("id").asText());
                });
    }

    JsonNode credential(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    ObjectNode b;
                    if (id == null) {
                        resources.validate("credential", input);
                        resources.get(c, a, "provider", input.path("providerId").asText(), null, false);
                        return Resources.publicView(
                                "credential",
                                resources.createCredential(
                                        c,
                                        a,
                                        input.path("providerId").asText(),
                                        input.path("alias").asText(),
                                        input.path("secret").asText()));
                    } else {
                        fields(input, "enabled", "revoke", "secret");
                        b = (ObjectNode) resources.get(c, a, "credential", id, null, true);
                        if (b.path("revoked").asBoolean()) throw fail(409, "CREDENTIAL_REVOKED");
                        if (input.has("enabled")) {
                            if (!input.path("enabled").isBoolean())
                                throw fail(400, "INVALID_ENABLED");
                            b.set("enabled", input.get("enabled"));
                        }
                        if (input.has("revoke") && !input.path("revoke").isBoolean())
                            throw fail(400, "INVALID_REVOKE");
                        if (input.path("revoke").asBoolean()) {
                            b.put("revoked", true).put("enabled", false);
                        }
                        Resources.strip(b);
                    }
                    return Resources.publicView(
                            "credential",
                            resources.saveVersion(
                                    c,
                                    a,
                                    "credential",
                                    id,
                                    b,
                                    null,
                                    input.has("secret") ? secret(input, "secret", 8192) : null));
                });
    }

    private void validateEndpoints(JsonNode body) {
        for (JsonNode endpoint : body.path("endpointConfig")) {
            String mode = endpoint.path("addressMode").asText("inherit");
            if (mode.equals("model-base") && !endpoint.hasNonNull("baseUrlOverride")
                    || mode.equals("full-url") && !endpoint.hasNonNull("requestUrl"))
                throw fail(400, "MODEL_ENDPOINT_REQUIRED");
            for (String field : List.of("statusUrlTemplate", "cancelUrlTemplate"))
                if (endpoint.has(field)) {
                    String v = endpoint.path(field).asText();
                    if (v.indexOf("{taskId}") < 0
                            || v.indexOf("{taskId}") != v.lastIndexOf("{taskId}")
                            || v.replace("{taskId}", "").contains("{"))
                        throw fail(400, "INVALID_TASK_URL_TEMPLATE");
                }
            for (String key :
                    List.of(
                            "baseUrl",
                            "baseUrlOverride",
                            "requestUrl",
                            "statusUrlTemplate",
                            "cancelUrlTemplate",
                            "resultUrlTemplate"))
                if (endpoint.has(key))
                    resources.modelEndpoint(endpoint.path(key).asText().replace("{taskId}", "test-task"));
        }
    }

    private void deploymentValid(Connection c, Accounts.Actor a, JsonNode body) throws Exception {
        resources.validate("deployment", body);
        var provider = resources.get(c, a, "provider", body.path("providerId").asText(), null, false);
        var cred = resources.get(c, a, "credential", body.path("credentialId").asText(), null, false);
        if (!cred.path("providerId").equals(provider.path("id"))
                || !cred.path("enabled").asBoolean()
                || cred.path("revoked").asBoolean()) throw fail(400, "CREDENTIAL_UNAVAILABLE");
        validateEndpoints(body);
    }

    private static String effectiveBaseUrl(JsonNode deployment, JsonNode provider) {
        var chat = deployment.path("config").path("endpointConfig").path("chat");
        String mode = chat.path("addressMode").asText("inherit");
        if (mode.equals("model-base") && !chat.path("baseUrlOverride").asText().isBlank()) {
            return chat.path("baseUrlOverride").asText();
        }
        if (mode.equals("full-url") && !chat.path("requestUrl").asText().isBlank()) {
            String requestUrl = chat.path("requestUrl").asText();
            for (String suffix : MODEL_URL_SUFFIXES) {
                if (requestUrl.endsWith(suffix)) {
                    return requestUrl.substring(0, requestUrl.length() - suffix.length());
                }
            }
        }
        return provider == null ? "" : provider.path("baseUrl").asText("");
    }

    static ObjectNode enrichDeployment(JsonNode deployment, JsonNode provider, JsonNode credential) {
        ObjectNode out = (ObjectNode) Resources.publicView("deployment", deployment);
        out.remove("visionConfigured");
        if (out.path("config") instanceof ObjectNode config && config.has("capabilities"))
            config.set("capabilities", ModelCatalogVision.capabilities(deployment, provider).deepCopy());
        boolean credActive =
                credential != null
                        && credential.path("enabled").asBoolean()
                        && !credential.path("revoked").asBoolean();
        boolean providerActive = provider != null && provider.path("enabled").asBoolean(true);
        out.put("protocol", provider == null ? "openai" : provider.path("protocol").asText("openai"));
        out.put("baseUrl", effectiveBaseUrl(deployment, provider));
        out.put("sourceName", provider == null ? "" : provider.path("name").asText(""));
        if (provider != null && provider.hasNonNull("catalogProviderId"))
            out.put("catalogProviderId", provider.path("catalogProviderId").asText());
        else out.putNull("catalogProviderId");
        if (out.hasNonNull("catalogModelId") && !out.path("parameterContracts").has("chat")
                && out.at("/config/capabilities") instanceof ObjectNode caps
                && caps.path("parameters").isEmpty()) {
            for (var op : caps.path("operations")) {
                if (!"chat".equals(op.asText())) continue;
                var keys = new LinkedHashSet<String>();
                for (var definition : ModelParameters.definitions(deployment, "chat"))
                    if ("supported".equals(definition.path("support").asText()))
                        keys.add(definition.path("key").asText());
                if (!keys.isEmpty()) caps.set("parameters", node(keys));
                break;
            }
        }
        out.put("apiKeyConfigured", credActive);
        out.put("apiKeyMask", credActive ? CredentialProtection.MASK : "");
        out.put("available", out.path("enabled").asBoolean(true) && providerActive && credActive);
        return out;
    }

    private String defaultDeploymentId(Connection c, WorkspaceScope scope) throws Exception {
        long now = System.currentTimeMillis();
        var args = new ArrayList<Object>();
        String authority = scope.authority(args, now);
        try {
            var row =
                    one(
                            c,
                            "SELECT d.deployment_id FROM ("
                                    + authority
                                    + ") sc JOIN studio_user_model_default_view d ON"
                                    + " d.tenant_id=sc.tenant_id AND"
                                    + " d.space_id=sc.space_id AND"
                                    + " d.user_id=sc.user_id",
                            args.toArray());
            return row == null ? null : text(row, "deployment_id");
        } catch (java.sql.SQLException e) {
            if ("42S02".equals(e.getSQLState())
                    || e.getErrorCode() == 42102
                    || e.getErrorCode() == 42104) return null;
            throw e;
        }
    }

    List<JsonNode> listDeployments(WorkspaceScope scope) throws Exception {
        record DeploymentBundle(Map<String, List<JsonNode>> lists, String defaultId) {}
        var bundle =
                resources.db.read(
                        c ->
                                new DeploymentBundle(
                                        resources.privateLists(c, scope, "provider", "credential", "deployment"),
                                        defaultDeploymentId(c, scope)));
        var lists = bundle.lists();
        String defaultId = bundle.defaultId();
        var providers = new HashMap<String, JsonNode>();
        for (var p : lists.get("provider")) providers.put(p.path("id").asText(), p);
        var credentials = new HashMap<String, JsonNode>();
        for (var cr : lists.get("credential")) credentials.put(cr.path("id").asText(), cr);
        var out = new ArrayList<JsonNode>();
        JsonNode defaultItem = null;
        for (var dep : lists.get("deployment")) {
            ObjectNode enriched =
                    enrichDeployment(
                            dep,
                            providers.get(dep.path("providerId").asText()),
                            credentials.get(dep.path("credentialId").asText()));
            if (defaultId != null
                    && defaultItem == null
                    && defaultId.equals(enriched.path("id").asText())) {
                defaultItem = enriched;
            } else {
                out.add(enriched);
            }
        }
        if (defaultItem != null) out.add(0, defaultItem);
        return out;
    }

    private int countOtherDeploymentRefs(
            Connection c, Accounts.Actor a, String field, String refId, String excludeId)
            throws Exception {
        var rows =
                rows(
                        c,
                        "SELECT r.id,v.body_json FROM studio_res_item_view r JOIN"
                            + " studio_res_version_view v ON v.resource_id=r.id AND"
                            + " v.revision=r.revision WHERE r.kind='deployment' AND r.tenant_id=?"
                            + " AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE",
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        int count = 0;
        for (var row : rows) {
            if (text(row, "id").equals(excludeId)) continue;
            var body = ConfigurationStore.JSON.readTree(text(row, "body_json"));
            if (refId.equals(body.path(field).asText())) count++;
        }
        return count;
    }

    private void retireCredential(Connection c, Accounts.Actor a, String credId) throws Exception {
        var row =
                one(
                        c,
                        "SELECT id FROM studio_res_item_view WHERE id=? AND kind='credential'"
                            + " AND tenant_id=? AND space_id=? AND owner_id=? AND deleted=FALSE",
                        credId,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        if (row == null) return;
        var cred = (ObjectNode) resources.get(c, a, "credential", credId, null, true);
        if (!cred.path("revoked").asBoolean()) {
            cred.put("revoked", true).put("enabled", false);
            Resources.strip(cred);
            resources.saveVersion(c, a, "credential", credId, cred, null, null);
        }
        update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", credId);
        audit(c, a, "credential.deleted", credId);
    }

    private void retireProvider(Connection c, Accounts.Actor a, String providerId) throws Exception {
        var row =
                one(
                        c,
                        "SELECT id FROM studio_res_item_view WHERE id=? AND kind='provider'"
                            + " AND tenant_id=? AND space_id=? AND owner_id=? AND deleted=FALSE",
                        providerId,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        if (row == null) return;
        update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", providerId);
        audit(c, a, "provider.deleted", providerId);
    }

    JsonNode createModel(Accounts.Actor a, JsonNode input) throws Exception {
        fields(
                input,
                "name",
                "model",
                "contextWindow",
                "protocol",
                "baseUrl",
                "apiKey",
                "capabilities",
                "parameters",
                "endpointConfig");
        String name = required(input, "name", 80),
                model = required(input, "model", 160),
                protocol = required(input, "protocol", 32),
                baseUrl = required(input, "baseUrl", 500),
                apiKey = secret(input, "apiKey", 8192);
        var p =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", name)
                        .put("protocol", protocol)
                        .put("baseUrl", baseUrl);
        resources.validate("provider", p);
        resources.modelEndpoint(baseUrl);
        if (protocol.equals("mock")) throw fail(400, "MOCK_PROTOCOL_DISABLED");
        CredentialProtection.validate("credential", apiKey, name, baseUrl, model);
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    p.put("origin", "custom").put("enabled", true);
                    var savedProvider = resources.save(c, a, "provider", null, p, null);
                    String providerId = savedProvider.path("id").asText();
                    var savedCred = resources.createCredential(c, a, providerId, name + " API Key", apiKey);
                    String credentialId = savedCred.path("id").asText();
                    var config =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("model", model)
                                    .put("providerId", providerId)
                                    .put("credentialId", credentialId);
                    config.set(
                            "capabilities",
                            input.has("capabilities")
                                    ? input.path("capabilities").deepCopy()
                                    : ConfigurationStore.JSON.createObjectNode());
                    config.set(
                            "parameters",
                            input.has("parameters") && input.path("parameters").isObject()
                                    ? input.path("parameters").deepCopy()
                                    : ConfigurationStore.JSON.createObjectNode());
                    if (input.hasNonNull("contextWindow")) config.set("contextWindow", input.get("contextWindow"));
                    config.set(
                            "endpointConfig",
                            input.has("endpointConfig") && input.path("endpointConfig").isObject()
                                    ? input.path("endpointConfig").deepCopy()
                                    : ConfigurationStore.JSON.createObjectNode());
                    resources.validate("deployment", config);
                    validateEndpoints(config);
                    var b =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("providerId", providerId)
                                    .put("credentialId", credentialId)
                                    .put("enabled", true);
                    b.set("config", config);
                    var savedDep = resources.save(c, a, "deployment", null, b, null);
                    return enrichDeployment(
                            savedDep,
                            Resources.publicView("provider", savedProvider),
                            Resources.publicView("credential", savedCred));
                });
    }

    JsonNode updateModel(Accounts.Actor a, String id, JsonNode input) throws Exception {
        fields(
                input,
                "name",
                "model",
                "contextWindow",
                "protocol",
                "baseUrl",
                "apiKey",
                "capabilities",
                "parameters",
                "endpointConfig");
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var old = (ObjectNode) resources.get(c, a, "deployment", id, null, true);
                    String oldProviderId = old.path("providerId").asText(),
                            oldCredId = old.path("credentialId").asText();
                    var oldProvider = (ObjectNode) resources.get(c, a, "provider", oldProviderId, null, true);
                    var oldCred = (ObjectNode) resources.get(c, a, "credential", oldCredId, null, true);
                    String name =
                            input.has("name") && !input.path("name").isNull()
                                    ? required(input, "name", 80)
                                    : old.path("name").asText();
                    String oldModelId = old.at("/config/model").asText();
                    String modelName =
                            input.has("model") && !input.path("model").isNull()
                                    ? required(input, "model", 160)
                                    : oldModelId;
                    String oldEffectiveBaseUrl = effectiveBaseUrl(old, oldProvider);
                    String targetProtocol =
                            input.has("protocol")
                                            && !input.path("protocol").isNull()
                                            && !input.path("protocol").asText().isEmpty()
                                    ? input.path("protocol").asText()
                                    : oldProvider.path("protocol").asText();
                    String targetBaseUrl =
                            input.has("baseUrl")
                                            && !input.path("baseUrl").isNull()
                                            && !input.path("baseUrl").asText().isEmpty()
                                    ? input.path("baseUrl").asText()
                                    : oldEffectiveBaseUrl;
                    boolean endpointChanged =
                            !targetProtocol.equals(oldProvider.path("protocol").asText())
                                    || !targetBaseUrl.equals(oldEffectiveBaseUrl);
                    String newSecret = null;
                    if (input.has("apiKey")
                            && !input.path("apiKey").isNull()
                            && !input.path("apiKey").asText().isEmpty()) {
                        newSecret = secret(input, "apiKey", 8192);
                    }

                    boolean providerShared = countOtherDeploymentRefs(c, a, "providerId", oldProviderId, id) > 0;
                    boolean credShared = countOtherDeploymentRefs(c, a, "credentialId", oldCredId, id) > 0;
                    JsonNode activeProvider = oldProvider;
                    JsonNode activeCred = oldCred;
                    String activeProviderId = oldProviderId;
                    String activeCredId = oldCredId;
                    boolean retireOldProvider = false;
                    boolean retireOldCred = false;

                    if (endpointChanged) {
                        var p =
                                ConfigurationStore.JSON
                                        .createObjectNode()
                                        .put("name", name)
                                        .put("protocol", targetProtocol)
                                        .put("baseUrl", targetBaseUrl);
                        resources.validate("provider", p);
                        resources.modelEndpoint(targetBaseUrl);
                        if (targetProtocol.equals("mock"))
                            throw fail(400, "MOCK_PROTOCOL_DISABLED");
                        p.put("origin", "custom").put("enabled", true);
                        if (!providerShared
                                && !oldProvider.hasNonNull("catalogProviderId")
                                && sameOrigin(oldProvider.path("baseUrl").asText(), targetBaseUrl)
                                && targetProtocol.equals(oldProvider.path("protocol").asText())) {
                            activeProvider = resources.save(c, a, "provider", oldProviderId, p, null);
                        } else {
                            activeProvider = resources.save(c, a, "provider", null, p, null);
                            activeProviderId = activeProvider.path("id").asText();
                            String secretToSeal =
                                    newSecret != null
                                            ? newSecret
                                            : resources.modelSecret(a, oldCred, oldProviderId);
                            CredentialProtection.validate("credential", secretToSeal, name, targetBaseUrl, modelName);
                            activeCred = resources.createCredential(
                                    c, a, activeProviderId, name + " API Key", secretToSeal);
                            activeCredId = activeCred.path("id").asText();
                            newSecret = null;
                            retireOldProvider = !providerShared;
                            retireOldCred = !credShared;
                        }
                    }

                    if (newSecret != null) {
                        CredentialProtection.validate(
                                "credential",
                                newSecret,
                                name,
                                activeProvider.path("baseUrl").asText(),
                                modelName);
                        if (!credShared && !oldCred.path("revoked").asBoolean()) {
                            var meta = (ObjectNode) oldCred.deepCopy();
                            meta.put("enabled", true).put("revoked", false);
                            Resources.strip(meta);
                            activeCred =
                                    resources.saveVersion(c, a, "credential", oldCredId, meta, null, newSecret);
                            activeCredId = activeCred.path("id").asText();
                        } else {
                            activeCred =
                                    resources.createCredential(c, a, activeProviderId, name + " API Key", newSecret);
                            activeCredId = activeCred.path("id").asText();
                        }
                    }

                    var oldConfig = old.path("config");
                    var config =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("model", modelName)
                                    .put("providerId", activeProviderId)
                                    .put("credentialId", activeCredId);
                    config.set(
                            "capabilities",
                            input.has("capabilities") && input.path("capabilities").isObject()
                                    ? input.path("capabilities").deepCopy()
                                    : oldConfig.path("capabilities").deepCopy());
                    config.set(
                            "parameters",
                            input.has("parameters") && input.path("parameters").isObject()
                                    ? input.path("parameters").deepCopy()
                                    : oldConfig.has("parameters")
                                            ? oldConfig.path("parameters").deepCopy()
                                            : ConfigurationStore.JSON.createObjectNode());
                    JsonNode nextEndpointConfig;
                    if (input.has("endpointConfig") && input.path("endpointConfig").isObject()) {
                        nextEndpointConfig = input.path("endpointConfig").deepCopy();
                    } else if (endpointChanged) {
                        nextEndpointConfig = ConfigurationStore.JSON.createObjectNode();
                    } else {
                        nextEndpointConfig =
                                oldConfig.has("endpointConfig")
                                        ? oldConfig.path("endpointConfig").deepCopy()
                                        : ConfigurationStore.JSON.createObjectNode();
                    }
                    config.set("endpointConfig", nextEndpointConfig);
                    boolean identityUnchanged = !endpointChanged && modelName.equals(oldModelId);
                    // An omitted field preserves capacity on the same route only. Explicit null clears it.
                    if (input.hasNonNull("contextWindow")) config.set("contextWindow", input.get("contextWindow"));
                    else if (!input.has("contextWindow") && identityUnchanged
                            && sameChatRoute(oldConfig.at("/endpointConfig/chat"), nextEndpointConfig.path("chat"))
                            && oldConfig.hasNonNull("contextWindow"))
                        config.set("contextWindow", oldConfig.get("contextWindow"));
                    resources.validate("deployment", config);
                    validateEndpoints(config);

                    var body =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", name)
                                    .put("providerId", activeProviderId)
                                    .put("credentialId", activeCredId)
                                    .put("enabled", true);
                    for (String preserve : List.of("personalDefaults", "definitionVersion")) {
                        if (old.has(preserve)) body.set(preserve, old.get(preserve).deepCopy());
                    }
                    if (identityUnchanged) {
                        if (old.hasNonNull("catalogModelId") && (input.at("/capabilities/vision").isBoolean()
                                || old.path("visionConfigured").asBoolean()))
                            body.put("visionConfigured", true);
                        for (String preserve :
                                List.of(
                                        "catalogModelId",
                                        "publicModelVersionId",
                                        "catalogRevision",
                                        "parameterContracts")) {
                            if (old.has(preserve)) body.set(preserve, old.get(preserve).deepCopy());
                        }
                    }
                    body.set("config", config);
                    var savedDep = resources.save(c, a, "deployment", id, body, null);
                    if (retireOldCred) retireCredential(c, a, oldCredId);
                    if (retireOldProvider) retireProvider(c, a, oldProviderId);
                    return enrichDeployment(
                            savedDep,
                            Resources.publicView("provider", activeProvider),
                            Resources.publicView("credential", activeCred));
                });
    }

    Object deleteModel(Accounts.Actor a, String id) throws Exception {
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var old = resources.get(c, a, "deployment", id, null, true);
                    String providerId = old.path("providerId").asText(),
                            credId = old.path("credentialId").asText();
                    update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", id);
                    audit(c, a, "deployment.deleted", id);
                    try {
                        update(
                                c,
                                "DELETE FROM studio_user_model_default_view WHERE tenant_id=?"
                                    + " AND space_id=? AND user_id=? AND deployment_id=?",
                                a.tenantId(),
                                a.spaceId(),
                                a.userId(),
                                id);
                    } catch (java.sql.SQLException e) {
                        if (!"42S02".equals(e.getSQLState())
                                && e.getErrorCode() != 42102
                                && e.getErrorCode() != 42104) throw e;
                    }
                    if (!credId.isEmpty()
                            && countOtherDeploymentRefs(c, a, "credentialId", credId, id) == 0) {
                        retireCredential(c, a, credId);
                    }
                    if (!providerId.isEmpty()
                            && countOtherDeploymentRefs(c, a, "providerId", providerId, id) == 0) {
                        retireProvider(c, a, providerId);
                    }
                    return Map.of("ok", true, "id", id);
                });
    }

    Object checkDeployment(Accounts.Actor a, JsonNode body) throws Exception {
        return resources.db.read(
                c -> {
                    deploymentValid(c, a, body);
                    return Map.of(
                            "ok", true, "message", "配置和凭据引用检查通过；未调用模型生成内容", "endpoints", List.of());
                });
    }

    JsonNode deployment(Accounts.Actor a, String id, JsonNode input) throws Exception {
        return resources.db.tx(
                c -> {
                    deploymentValid(c, a, input);
                    var b =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", input.path("name").asText())
                                    .put("providerId", input.path("providerId").asText())
                                    .put("credentialId", input.path("credentialId").asText())
                                    .put("enabled", true);
                    var config = (ObjectNode) input.deepCopy();
                    if (!config.has("parameters"))
                        config.set("parameters", ConfigurationStore.JSON.createObjectNode());
                    if (!config.has("endpointConfig"))
                        config.set("endpointConfig", ConfigurationStore.JSON.createObjectNode());
                    b.set("config", config);
                    return Resources.publicView("deployment", resources.save(c, a, "deployment", id, b, null));
                });
    }

    Object parameterSettings(Accounts.Actor a, String id, String operation, String parameterBase)
            throws Exception {
        if (parameterBase != null && !"provider-default".equals(parameterBase))
            throw fail(400, "INVALID_PARAMETER_BASE");
        return resources.db.read(
                c -> {
                    var model = resources.get(c, a, "deployment", id, null, false);
                    var definitions = parameterBase == null
                            ? ModelParameters.definitions(model, operation)
                            : PlaygroundParameters.definitions(model, operation);
                    var defaults = parameterBase == null
                            ? ModelParameters.activeDefaults(definitions, model.path("personalDefaults").path(operation))
                            : ConfigurationStore.JSON.createObjectNode();
                    var resolved = ModelParameters.resolve(definitions, defaults);
                    return Map.of(
                            "deploymentId", id,
                            "operation", operation,
                            "definitions", definitions,
                            "personalDefaults", defaults,
                            "resolvedParameters", resolved.parameters(),
                            "omittedParameters", resolved.omitted(),
                            "parameterDefinitionVersion", resolved.version());
                });
    }

    Object parameterDefaults(Accounts.Actor a, String id, JsonNode input) throws Exception {
        fields(input, "operation", "expectedDefinitionVersion", "settings");
        resources.validate("parameter-settings", input.path("settings"));
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var model = (ObjectNode) resources.get(c, a, "deployment", id, null, true);
                    String operation = required(input, "operation", 32);
                    var resolved =
                            ModelParameters.resolve(
                                    ModelParameters.definitions(model, operation),
                                    input.path("settings"));
                    if (!input.path("expectedDefinitionVersion").isIntegralNumber()
                            || input.path("expectedDefinitionVersion").asLong() != resolved.version())
                        throw fail(409, "PARAMETER_DEFINITION_CONFLICT");
                    model.put(
                            "definitionVersion",
                            model.path("definitionVersion").asLong(model.path("revision").asLong()));
                    var defaults = model.withObject("personalDefaults");
                    defaults.set(operation, input.get("settings"));
                    Resources.strip(model);
                    resources.save(c, a, "deployment", id, model, null);
                    return Map.of(
                            "deploymentId", id,
                            "settings", input.get("settings"),
                            "parameterDefinitionVersion", resolved.version());
                });
    }

    Object modelOptions(WorkspaceScope scope) throws Exception {
        var lists = resources.privateLists(scope, "provider", "credential", "deployment");
        var providers = new HashMap<String, JsonNode>();
        for (var p : lists.get("provider")) providers.put(p.path("id").asText(), p);
        var credentials = new HashMap<String, JsonNode>();
        for (var c : lists.get("credential")) credentials.put(c.path("id").asText(), c);
        var out = new ArrayList<Object>();
        for (var model : lists.get("deployment")) {
            var p = providers.get(model.path("providerId").asText());
            var c = credentials.get(model.path("credentialId").asText());
            if (p == null
                    || c == null
                    || !c.path("enabled").asBoolean()
                    || c.path("revoked").asBoolean()
                    || p.has("enabled") && !p.path("enabled").asBoolean()) continue;
            boolean chat = false;
            for (var op : model.path("config").path("capabilities").path("operations"))
                if (op.asText().equals("chat")) chat = true;
            String tools = "unverified";
            if (chat)
                for (var d : ModelParameters.definitions(model, "chat"))
                    if (d.path("key").asText().equals("tools")) tools = d.path("support").asText();
            out.add(
                    Map.of(
                            "id", model.path("id").asText(),
                            "available", chat,
                            "background", chat,
                            "stream", chat,
                            "tools", tools,
                            "verification", "not-live-verified"));
        }
        return Map.of("items", out);
    }
}
