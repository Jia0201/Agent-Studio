package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.UserModelDefaults;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

/** Member preference only. No other deployment or credential properties cross this boundary. */
public final class ModelDefaultApi {
    private static final ContractValidator INPUT =
            new ContractValidator("model-default.v1.schema.json");
    private final Resources resources;
    private final UserModelDefaults defaults;
    private final BuilderPreloader builders;

    public ModelDefaultApi(Resources resources) {
        this(resources, null);
    }

    public ModelDefaultApi(Resources resources, BuilderPreloader builders) {
        this.builders = builders;
        this.resources = resources;
        this.defaults = new UserModelDefaults(resources.db);
    }

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        if (!exchange.getRequestURI().getPath().equals("/api/model-default")) return null;
        boolean write = exchange.getRequestMethod().equals("PUT");
        if (!write && !exchange.getRequestMethod().equals("GET"))
            throw fail(405, "METHOD_NOT_ALLOWED");
        var catalog = BuilderCatalog.modelsOnly(resources, actor);
        String selected;
        if (write) {
            selected = selection(HttpApi.body(exchange), catalog);
            defaults.set(actor.principal(), selected);
        } else {
            selected = catalog.availableModel(defaults.get(actor.principal()));
        }
        if (builders != null) builders.catalog(actor, catalog.recommendedModel(selected, null));
        var response = JSON.createObjectNode().put("deploymentId", selected);
        response.set("models", catalog.models);
        return HttpApi.ok(response);
    }

    static String selection(JsonNode body, BuilderCatalog catalog) {
        if (!INPUT.valid(body)) throw fail(400, "INVALID_MODEL_DEFAULT");
        String id = body.get("deploymentId").asText(null);
        if (id != null && catalog.availableModel(id) == null)
            throw fail(400, "MODEL_DEFAULT_UNAVAILABLE");
        return id;
    }
}
