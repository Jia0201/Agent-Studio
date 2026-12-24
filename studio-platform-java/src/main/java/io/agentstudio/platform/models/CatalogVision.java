package io.agentstudio.platform.models;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.parameters.ModelCatalogVision;

/** Forwarding shim kept for models package callers and tests. */
public final class CatalogVision {
    private CatalogVision() {}

    static boolean supports(String provider, JsonNode config) {
        return ModelCatalogVision.supports(provider, config);
    }

    public static JsonNode capabilities(JsonNode deployment, JsonNode provider) {
        return ModelCatalogVision.capabilities(deployment, provider);
    }
}
