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
            String url = directoryAddress(endpoint);
            if (url != null) return url;
        }
        throw fail(422, "MODEL_DIRECTORY_UNSUPPORTED");
    }

    private static String directoryAddress(String endpoint) {
        for (var suffix : List.of("/openai/chat/completions", "/chat/completions", "/responses", "/messages"))
            if (endpoint.endsWith(suffix))
                return endpoint.substring(0, endpoint.length() - suffix.length()) + "/models";
        return null;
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
        applyChoices(input, models);
        // Use only this authenticated listing, matched to the final route (including workspace).
        // Never mutate the shared catalog or reuse a similarly named model on a different endpoint.
        for (var it = models.listIterator(); it.hasNext();) {
            var selected = it.next();
            var model = selected.model();
            String mid = model.path("id").asText();
            var window = remote.contextWindows().get(mid);
            var chat = selected.routes().get("chat");
            if (chat == null || window == null || ProviderModelClient.contextWindow(model) > 0) continue;
            var endpoint = ProviderCatalog.url(chat.path("requestUrl").asText(), id,
                    input.path("profileId").asText(), input, mid);
            if (!url.equals(directoryAddress(endpoint))) continue;
            ObjectNode copy = model.deepCopy();
            copy.put("contextWindow", window);
            it.set(new ProviderCatalog.Selection(copy, selected.routes()));
        }
        return new Listing(new ProviderCatalog.Plan(provider, models, List.of()), remote.requests());
    }

    // Choices are hints for unrecognized live IDs only. URLs, adapters and operations remain server-owned.
    private void applyChoices(JsonNode input, List<ProviderCatalog.Selection> models) {
        if (!input.has("routeChoices")) return;
        var choices = (ObjectNode) input.get("routeChoices").deepCopy();
        var wanted = new HashSet<String>();
        input.path("modelIds").forEach(value -> wanted.add(value.asText()));
        for (var it = models.listIterator(); it.hasNext();) {
            var selection = it.next();
            var mid = selection.model().path("id").asText();
            var route = choices.remove(mid);
            if (route == null) continue;
            if (!wanted.contains(mid) || !selection.routes().isEmpty())
                throw fail(400, "INVALID_CATALOG_MODEL");
            ObjectNode configured = selection.model().deepCopy();
            configured.putArray("routeIds").add(route.asText());
            var resolved = ProviderCatalog.selection(provider, configured);
            if (resolved.routes().isEmpty()) throw fail(400, "INVALID_CATALOG_MODEL");
            it.set(resolved);
        }
        if (!choices.isEmpty()) throw fail(400, "INVALID_CATALOG_MODEL");
    }
}
