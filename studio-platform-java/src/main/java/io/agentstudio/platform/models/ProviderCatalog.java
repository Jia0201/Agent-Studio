package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.parameters.CatalogChatParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import java.util.*;

/** Live provider selection and import. Legacy snapshot requests keep their original semantics. */
public final class ProviderCatalog {
    final Resources resources;

    public ProviderCatalog(Resources resources) {
        this.resources = resources;
    }

    record Selection(JsonNode model, Map<String, JsonNode> routes) {}

    record Plan(JsonNode provider, List<Selection> selected, List<Map<String, String>> skipped) {}

    public Object cards() {
        var result = ConfigurationStore.JSON.createObjectNode();
        result.set("revision", resources.catalog.path("revision"));
        var providers = result.putArray("providers");
        for (var provider : resources.catalog.path("providers")) {
            var card = providers.addObject();
            for (var field : List.of("id", "name", "region", "connectionProfiles", "connectionFields"))
                card.set(field, provider.path(field));
            var routes = card.putArray("routes");
            for (var route : provider.path("routes")) {
                var item = routes.addObject();
                for (var field : List.of("id", "runtimeStatus", "operations"))
                    item.set(field, route.path(field));
            }
        }
        return result;
    }

    private JsonNode provider(String id) {
        for (var p : resources.catalog.path("providers"))
            if (p.path("id").asText().equals(id)) return p;
        throw fail(404, "CATALOG_PROVIDER_NOT_FOUND");
    }

    public Object discover(String id, JsonNode input) {
        return new ProviderDirectory(resources, provider(id)).discover(input);
    }

    static Selection selection(JsonNode provider, JsonNode model) {
        var routes = new LinkedHashMap<String, JsonNode>();
        for (var routeId : model.path("routeIds"))
            for (var route : provider.path("routes"))
                if (route.path("id").equals(routeId)
                        && route.path("runtimeStatus").asText().equals("implemented-unverified")
                        && !route.path("adapter").asText().equals("unsupported"))
                    for (var operation : route.path("operations"))
                        routes.putIfAbsent(operation.asText(), route);
        return new Selection(model, routes);
    }

    Plan plan(String id) {
        var provider = provider(id);
        var selected = new ArrayList<Selection>();
        var skipped = new ArrayList<Map<String, String>>();
        for (var model : provider.path("models")) {
            var selection = selection(provider, model);
            String reason =
                    !model.path("recommended").asBoolean()
                            ? "不是默认推荐模型"
                            : selection.routes().isEmpty() ? "当前操作适配器尚未实现" : null;
            if (reason != null)
                skipped.add(
                        Map.of("catalogModelId", model.path("id").asText(), "reasonLabel", reason));
            else selected.add(selection);
        }
        return new Plan(provider, selected, skipped);
    }

    String connectionName(Plan plan, JsonNode input) {
        if (input.has("connectionName")
                && !input.path("connectionName").isNull()
                && !input.path("connectionName").asText().isBlank()) {
            return required(input, "connectionName", 80);
        }
        return plan.provider().path("name").asText();
    }

    String profileId(Plan plan, JsonNode input) {
        if (input.has("profileId")
                && !input.path("profileId").isNull()
                && !input.path("profileId").asText().isBlank()) {
            return required(input, "profileId", 80);
        }
        var profiles = plan.provider().path("connectionProfiles");
        if (profiles.isArray() && !profiles.isEmpty()) return profiles.get(0).path("id").asText();
        return "default";
    }

    List<Selection> selectedModels(Plan plan, JsonNode input) {
        if (!input.has("modelIds") || input.path("modelIds").isNull()) return plan.selected();
        if (!input.path("modelIds").isArray() || input.path("modelIds").isEmpty())
            throw fail(400, "CATALOG_MODELS_REQUIRED");
        var wanted = new LinkedHashSet<String>();
        for (var node : input.path("modelIds")) {
            if (!node.isTextual() || node.asText().isBlank())
                throw fail(400, "INVALID_CATALOG_MODEL");
            wanted.add(node.asText());
        }
        var chosen = new ArrayList<Selection>();
        var available = new HashSet<String>();
        for (var item : plan.selected()) {
            String mid = item.model().path("id").asText();
            if (item.routes().isEmpty()) continue;
            available.add(mid);
            if (wanted.contains(mid)) chosen.add(item);
        }
        for (String req : wanted)
            if (!available.contains(req)) throw fail(400, "INVALID_CATALOG_MODEL");
        return chosen;
    }

    List<String> missing(Plan plan, JsonNode input) {
        connectionName(plan, input);
        String profile = profileId(plan, input);
        if (input.has("workspaceId")
                && !input.path("workspaceId").isNull()
                && !input.path("workspaceId").asText().isEmpty()
                && !input.path("workspaceId").asText().matches("[a-zA-Z0-9_-]{1,100}"))
            throw fail(400, "INVALID_WORKSPACE_ID");
        JsonNode found = null;
        for (var p : plan.provider().path("connectionProfiles"))
            if (p.path("id").asText().equals(profile)) found = p;
        if (found == null) throw fail(400, "INVALID_CONNECTION_PROFILE");
        var missing = new ArrayList<String>();
        for (var f : found.path("requiredInputs")) {
            String key = f.asText();
            if (key.equals("apiKey")
                    ? !input.path("apiKeyProvided").asBoolean()
                            && input.path("apiKey").asText().isEmpty()
                    : input.path(key).asText().isEmpty()) missing.add(key);
        }
        return missing;
    }

    public Object preview(String id, JsonNode input) {
        fields(input, "connectionName", "profileId", "workspaceId", "apiKeyProvided", "modelIds");
        var plan = plan(id);
        var missing = missing(plan, input);
        var chosen = selectedModels(plan, input);
        return Map.of(
                "provider",
                plan.provider(),
                "catalogRevision",
                resources.catalog.path("revision"),
                "missingFields",
                missing,
                "models",
                chosen.stream()
                        .map(
                                m ->
                                        Map.of(
                                                "catalogModelId",
                                                m.model().path("id").asText(),
                                                "displayName",
                                                m.model().path("displayName").asText(),
                                                "operations",
                                                m.routes().keySet(),
                                                "status",
                                                missing.isEmpty()
                                                        ? "unverified"
                                                        : "missing-config"))
                        .toList(),
                "skipped",
                plan.skipped(),
                "willContactUpstream",
                false);
    }

    static String url(String value, String provider, String profileId, JsonNode input, String model) {
        if (provider.equals("qwen") && profileId.equals("public-cn"))
            value =
                    value.replace(
                            "https://{workspaceId}.cn-beijing.maas.aliyuncs.com",
                            "https://dashscope.aliyuncs.com");
        return value.replace("{workspaceId}", input.path("workspaceId").asText(""))
                .replace(
                        "{modelId}",
                        java.net.URLEncoder.encode(model, java.nio.charset.StandardCharsets.UTF_8)
                                .replace("+", "%20"));
    }

    private JsonNode receipt(java.sql.Connection c, Accounts.Actor actor, String scope,
            String key, String hash) throws Exception {
        var prior = one(c, "SELECT digest,response_json FROM studio_biz_request_view"
                + " WHERE actor_id=? AND scope_id=? AND request_key=?", actor.userId(), scope, key);
        if (prior == null) return null;
        if (!text(prior, "digest").equals(hash)) throw fail(409, "IDEMPOTENCY_CONFLICT");
        return ConfigurationStore.JSON.readTree(text(prior, "response_json"));
    }

    public Object importConnection(Accounts.Actor a, String id, JsonNode input) throws Exception {
        boolean live = input.has("source");
        if (live) {
            if (!ProviderDirectory.IMPORT.valid(input))
                throw fail(400, "INVALID_MODEL_DIRECTORY_REQUEST");
        } else {
            fields(input, "connectionName", "profileId", "workspaceId", "apiKey",
                    "idempotencyKey", "modelIds");
        }
        String key = required(input, "idempotencyKey", 100);
        if (key.length() < 8) throw fail(400, "INVALID_IDEMPOTENCY_KEY");
        String hash = Passwords.digest(id + ":" + json(input));
        String scope = "catalog:" + a.spaceId();
        // Do not contact the provider on a retry of an already committed import.
        ProviderDirectory.Listing listing = null;
        if (live) {
            var prior = resources.db.read(c -> receipt(c, a, scope, key, hash));
            if (prior != null) return prior;
            listing = new ProviderDirectory(resources, provider(id)).read(input);
        }
        int requests = live ? listing.requests() : 0;
        var plan = live ? listing.plan() : plan(id);
        if (!missing(plan, input).isEmpty()) throw fail(400, "CONNECTION_FIELDS_REQUIRED");
        var chosen = selectedModels(plan, input);
        String connName = connectionName(plan, input);
        String resolvedProfile = profileId(plan, input);
        String secret = secret(input, "apiKey", 8192);
        if (secret.length() < 4) throw fail(400, "INVALID_CREDENTIAL");
        if (key.contains(secret) || input.path("workspaceId").asText("").contains(secret))
            throw fail(400, "INVALID_CREDENTIAL_METADATA");
        return resources.db.tx(
                c -> {
                    one(c, "SELECT id FROM studio_iam_user_view WHERE id=? FOR UPDATE", a.userId());
                    var prior = receipt(c, a, scope, key, hash);
                    if (prior != null) return prior;
                    if (chosen.isEmpty()) throw fail(409, "CATALOG_ROUTES_UNAVAILABLE");
                    var first = chosen.get(0);
                    var route = first.routes().values().iterator().next();
                    String endpoint =
                            url(
                                    route.path("requestUrl").asText(),
                                    id,
                                    resolvedProfile,
                                    input,
                                    first.model().path("id").asText());
                    resources.modelEndpoint(endpoint);
                    var uri = java.net.URI.create(endpoint);
                    String origin = uri.getScheme() + "://" + uri.getRawAuthority();
                    var p =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", connName)
                                    .put("protocol", route.path("protocol").asText("openai"))
                                    .put("baseUrl", origin)
                                    .put("origin", "builtin")
                                    .put("catalogProviderId", id)
                                    .put(
                                            "catalogRevision",
                                            resources.catalog.path("revision").asText())
                                    .put("profileId", resolvedProfile)
                                    .put("enabled", true);
                    p.putObject("connectionConfig")
                            .put("workspaceId", input.path("workspaceId").asText(""));
                    String provider =
                            resources.save(c, a, "provider", null, p, null).path("id").asText();
                    String credential =
                            resources
                                    .createCredential(c, a, provider, connName + " API Key", secret)
                                    .path("id")
                                    .asText();
                    var deploymentIds = new ArrayList<String>();
                    for (var selected : chosen)
                        deploymentIds.add(
                                saveModel(
                                        c,
                                        a,
                                        id,
                                        resolvedProfile,
                                        input,
                                        selected,
                                        provider,
                                        credential));
                    Object result =
                            Map.of(
                                    "providerId",
                                    provider,
                                    "credentialId",
                                    credential,
                                    "deploymentIds",
                                    deploymentIds,
                                    "created",
                                    chosen.stream()
                                            .map(
                                                    m ->
                                                            Map.of(
                                                                    "catalogModelId",
                                                                    m.model().path("id").asText(),
                                                                    "status",
                                                                    "unverified"))
                                            .toList(),
                                    "skipped",
                                    plan.skipped(),
                                    "catalogRevision",
                                    resources.catalog.path("revision"),
                                    "upstreamRequests",
                                    requests);
                    update(
                            c,
                            "INSERT INTO studio_biz_request_view"
                                + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                + " (?,?,?,?,?)",
                            a.userId(),
                            scope,
                            key,
                            hash,
                            io.agentstudio.platform.persistence.Jdbc.document(c, json(result)));
                    return result;
                });
    }

    String saveModel(
            java.sql.Connection c,
            Accounts.Actor a,
            String catalogId,
            String resolvedProfile,
            JsonNode input,
            Selection selected,
            String provider,
            String credential)
            throws Exception {
        var model = selected.model();
        // Materialize definitions only for selected live chat models, before pinning their version.
        if ("live".equals(input.path("source").asText())
                && selected.routes().containsKey("chat")
                && model.path("parameterContracts").isEmpty()) {
            ObjectNode dynamic = model.deepCopy();
            dynamic.set("parameterContracts",
                    CatalogChatParameters.contracts(catalogId, model.path("id").asText()));
            model = dynamic;
        }
        var config =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", model.path("displayName").asText())
                        .put("model", model.path("id").asText())
                        .put("providerId", provider)
                        .put("credentialId", credential);
        int window = ProviderModelClient.contextWindow(model);
        if (selected.routes().containsKey("chat") && window > 0) config.put("contextWindow", window);
        config.putObject("parameters");
        var caps = config.putObject("capabilities");
        caps.set("operations", node(selected.routes().keySet()));
        caps.put("cancel", false);
        var keys = new LinkedHashSet<String>();
        for (var contract : model.path("parameterContracts"))
            for (var d : contract.path("definitions"))
                if (d.path("support").asText().equals("supported"))
                    keys.add(d.path("key").asText());
        caps.set("parameters", node(keys));
        var endpoints = config.putObject("endpointConfig");
        String dialect =
                Map.of(
                                "qwen",
                                "qwen",
                                "deepseek",
                                "deepseek",
                                "xiaomi",
                                "mimo",
                                "kimi",
                                "kimi",
                                "anthropic",
                                "anthropic",
                                "google",
                                "gemini")
                        .getOrDefault(catalogId, "standard");
        for (var entry : selected.routes().entrySet()) {
            var route = entry.getValue();
            String address =
                    url(
                            route.path("requestUrl").asText(),
                            catalogId,
                            resolvedProfile,
                            input,
                            model.path("id").asText());
            resources.modelEndpoint(address);
            var e =
                    endpoints
                            .putObject(entry.getKey())
                            .put("adapter", route.path("adapter").asText())
                            .put("parameterDialect", dialect)
                            .put("addressMode", "full-url")
                            .put("requestUrl", address)
                            .put(
                                    "timeoutMs",
                                    route.path("mode").asText().equals("async") ? 180000 : 120000);
            if (route.has("statusUrlTemplate"))
                e.put(
                        "statusUrlTemplate",
                        url(
                                route.path("statusUrlTemplate").asText(),
                                catalogId,
                                resolvedProfile,
                                input,
                                model.path("id").asText()));
        }
        caps.put("vision", CatalogVision.supports(catalogId, config));
        resources.validate("deployment", config);
        ObjectNode body =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("name", model.path("displayName").asText())
                        .put("providerId", provider)
                        .put("credentialId", credential)
                        .put("enabled", true)
                        .put("catalogModelId", model.path("id").asText())
                        .put("publicModelVersionId", Passwords.digest(json(model)))
                        .put("catalogRevision", resources.catalog.path("revision").asText());
        body.set("config", config);
        body.set("parameterContracts", model.path("parameterContracts"));
        return resources.save(c, a, "deployment", null, body, null).path("id").asText();
    }
}
