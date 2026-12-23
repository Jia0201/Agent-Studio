package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.resources.Resources;

import java.util.*;

/** Lists only the selected provider. Vendor URLs and model capabilities stay server-owned. */
final class ProviderDirectory {
    private static final ContractValidator DISCOVER =
            new ContractValidator("provider-models.v1.schema.json", "discover");
    static final ContractValidator IMPORT =
            new ContractValidator("provider-models.v1.schema.json", "liveImport");

    private final Resources resources;
    private final JsonNode provider;
    private final String id;

    ProviderDirectory(Resources resources, JsonNode provider) {
        this.resources = resources;
        this.provider = provider;
        this.id = provider.path("id").asText();
    }

    record Listing(ProviderCatalog.Plan plan, int requests) {}

    String directoryUrl(String profile, String workspace) {
        if (id.equals("qwen")) {
            if (!profile.equals("public-cn") && !profile.equals("business-cn"))
                throw fail(400, "INVALID_CONNECTION_PROFILE");
            if (profile.equals("business-cn") && !workspace.matches("[A-Za-z0-9_-]{1,100}"))
                throw fail(400, "INVALID_WORKSPACE_ID");
        } else if (!profile.equals("default")) throw fail(400, "INVALID_CONNECTION_PROFILE");
        for (var route : provider.path("routes")) {
            if (!route.path("id").equals(provider.path("defaultRouteId"))) continue;
            String endpoint = ProviderCatalog.url(route.path("requestUrl").asText(), id, profile,
                    JSON.createObjectNode().put("workspaceId", workspace), "");
            for (var suffix : List.of("/openai/chat/completions", "/chat/completions",
                    "/responses", "/messages"))
                if (endpoint.endsWith(suffix))
                    return endpoint.substring(0, endpoint.length() - suffix.length()) + "/models";
        }
        throw fail(422, "MODEL_DIRECTORY_UNSUPPORTED");
    }

    Object discover(JsonNode input) {
        if (!DISCOVER.valid(input)) throw fail(400, "INVALID_MODEL_DIRECTORY_REQUEST");
        var result = JSON.createObjectNode();
        var models = result.putArray("models");
        for (var selection : read(input).plan().selected()) {
            var model = models.addObject().put("id", selection.model().path("id").asText());
            model.set("operations", node(selection.routes().keySet()));
        }
        return result;
    }

    Listing read(JsonNode input) {
        String url = directoryUrl(input.path("profileId").asText(), input.path("workspaceId").asText(""));
        String secret = secret(input, "apiKey", 8192);
        if (input.path("idempotencyKey").asText("").contains(secret))
            throw fail(400, "INVALID_CREDENTIAL_METADATA");
        var remote = ProviderModelClient.list(resources, id, url, secret);
        var known = new HashMap<String, JsonNode>();
        for (var model : provider.path("models")) known.put(model.path("id").asText(), model);
        var models = new ArrayList<ProviderCatalog.Selection>();
        for (String mid : remote.ids()) {
            // Local contracts can describe a returned ID, never add one to the response.
            var model = known.get(mid);
            if (model == null) {
                ObjectNode dynamic = JSON.createObjectNode().put("id", mid)
                        .put("displayName", mid.substring(0, Math.min(80, mid.length())));
                dynamic.set("routeIds", node(LiveModelRoutes.routeIds(id, mid)));
                dynamic.putObject("parameterContracts");
                model = dynamic;
            }
            models.add(ProviderCatalog.selection(provider, model));
        }
        return new Listing(new ProviderCatalog.Plan(provider, models, List.of()), remote.requests());
    }
}
