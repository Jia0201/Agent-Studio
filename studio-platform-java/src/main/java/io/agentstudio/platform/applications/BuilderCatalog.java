package io.agentstudio.platform.applications;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.util.*;

/** Model choices for selectors and preferences. Never expose endpoints or credentials. */
final class BuilderCatalog extends io.agentstudio.platform.resources.AgentModelCatalog {
    static BuilderCatalog modelsOnly(Resources resources, Accounts.Actor actor) throws Exception {
        return new BuilderCatalog(
                resources.privateLists(
                        WorkspaceScope.member(actor), "provider", "credential", "deployment"),
                resources.sessionMode);
    }

    String availableModel(String id) {
        return id != null && modelProtocols.containsKey(id) ? id : null;
    }

    String availableModel(String id, JsonNode draft) {
        if (availableModel(id) == null) return null;
        return RuntimePolicy.supportsProtocol(draft, modelProtocols.get(id), sessionMode) ? id : null;
    }

    String recommendedModel(String preference, String configured) {
        String personal = availableModel(preference);
        if (personal != null) return personal;
        for (var model : models) {
            if (configured == null
                    ? models.size() == 1
                    : configured.equals(model.path("model").asText()))
                return model.path("id").asText();
        }
        return null;
    }

    BuilderCatalog(Map<String, List<JsonNode>> items) {
        this(items, SessionMode.OFF);
    }

    BuilderCatalog(Map<String, List<JsonNode>> items, SessionMode sessionMode) {
        super(items, sessionMode);
    }
}
