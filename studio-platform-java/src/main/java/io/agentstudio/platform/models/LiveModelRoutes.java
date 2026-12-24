package io.agentstudio.platform.models;

import io.agentstudio.platform.parameters.ModelRouteRules;

import java.util.List;

/** Forwarding shim kept for models package callers and tests. */
final class LiveModelRoutes {
    private LiveModelRoutes() {}

    static List<String> routeIds(String providerId, String modelId) {
        return ModelRouteRules.routeIds(providerId, modelId);
    }
}
