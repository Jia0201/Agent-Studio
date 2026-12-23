package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.transport.HttpApi;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;

/** The workbench verifies the live session before this read-only administrator route. */
public record AgentGatewaySettingsApi(ExecutionLinks execution) {
    private static final ContractValidator POLICY =
            new ContractValidator("agent-gateway-policy.v1.schema.json");
    private static final List<String> FIELDS = List.of(
            "port", "bindScope", "sessionIsolation", "controlAuth", "dataAuth", "rejectBrowserHeaders",
            "publicGetPaths", "enabledRuntimes", "ipAllowlist", "modelEndpointAllowlistCount",
            "modelEndpointOrigins", "requestRateLimit", "httpMaxThreads", "httpBacklog", "scopedJsonMaxBytes");

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws IOException {
        if (!"/api/settings/agent-gateway".equals(exchange.getRequestURI().getPath())) return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        var owner = actor.memberPrincipal();
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            throw fail(405, "METHOD_NOT_ALLOWED");
        }
        if (exchange.getRequestURI().getRawQuery() != null || exchange.getRequestBody().read() != -1)
            throw fail(400, "INVALID_REQUEST");
        if (execution == null) throw fail(503, "AGENT_GATEWAY_UNAVAILABLE");
        return HttpApi.ok(policy(execution.agentGatewayPolicy(owner)));
    }

    private static ObjectNode policy(JsonNode source) {
        if (!POLICY.valid(source)) throw fail(503, "AGENT_GATEWAY_UNAVAILABLE");
        var origins = source.get("modelEndpointOrigins");
        if (origins.size() > source.get("modelEndpointAllowlistCount").intValue())
            throw fail(503, "AGENT_GATEWAY_UNAVAILABLE");
        String previous = "";
        for (var entry : origins) {
            String origin = entry.textValue();
            if (previous.compareTo(origin) >= 0 || !validOrigin(origin))
                throw fail(503, "AGENT_GATEWAY_UNAVAILABLE");
            previous = origin;
        }
        var result = JSON.createObjectNode();
        for (String field : FIELDS) {
            JsonNode value = source.get(field);
            // JSON Schema accepts 1.0 as an integer. Keep the wire types strict.
            if (value.isFloatingPointNumber()) throw fail(503, "AGENT_GATEWAY_UNAVAILABLE");
            result.set(field, value);
        }
        return result;
    }

    private static boolean validOrigin(String value) {
        try {
            var uri = URI.create(value);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || host.contains("%") || port == 0 || port > 65535
                    || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) return false;
            // Exact reconstruction also rejects user info, paths, queries and fragments.
            return value.equals(uri.getScheme() + "://" + host.toLowerCase(Locale.ROOT)
                    + (port == -1 ? "" : ":" + port));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }
}
