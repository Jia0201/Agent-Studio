package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.transport.HttpApi;

import java.net.URI;
import java.util.List;

/** Only platform administrators can read policy and configure the global tool rate. */
public record McpGatewayPolicyApi(PlatformMcpManagement management) {
    private static final ContractValidator POLICY =
            new ContractValidator("mcp-gateway-policy.v1.schema.json");

    private static final ContractValidator RATE_LIMIT =
            new ContractValidator("mcp-gateway-policy.v1.schema.json", "rateLimitUpdate");

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws Exception {
        String path = exchange.getRequestURI().getPath();
        boolean update = "/api/studio/mcp-gateway/rate-limit".equals(path);
        if (!update && !"/api/studio/mcp-gateway/policy".equals(path)) return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        actor.memberPrincipal();
        if (!(update ? "PUT" : "GET").equals(exchange.getRequestMethod())) throw fail(405, "METHOD_NOT_ALLOWED");
        if (exchange.getRequestURI().getRawQuery() != null) throw fail(400, "INVALID_REQUEST");
        if (update) return HttpApi.ok(configure(HttpApi.body(exchange, 1024)));
        if (exchange.getRequestBody().read() != -1) throw fail(400, "INVALID_REQUEST");
        return HttpApi.ok(policy());
    }

    ObjectNode configure(JsonNode update) {
        if (!RATE_LIMIT.valid(update) || !update.path("revision").isIntegralNumber()
                || !update.path("requestsPerSecond").isIntegralNumber()
                || update.path("revision").intValue() == Integer.MAX_VALUE)
            throw fail(400, "INVALID_MCP_RATE_LIMIT");
        if (management == null) throw fail(503, "MCP_GATEWAY_UNAVAILABLE");
        int revision = update.path("revision").intValue();
        int rate = update.path("requestsPerSecond").intValue();
        var body = JSON.createObjectNode().put("revision", revision).put("requestsPerSecond", rate);
        var result = management.policy(body);
        var expected = body.put("revision", revision + 1).put("enabled", rate > 0);
        if (!expected.equals(result)) throw fail(503, "MCP_GATEWAY_UNAVAILABLE");
        return expected;
    }

    ObjectNode policy() {
        if (management == null) throw fail(503, "MCP_GATEWAY_UNAVAILABLE");
        var source = management.policy(null);
        if (!POLICY.valid(source)) throw fail(503, "MCP_GATEWAY_UNAVAILABLE");
        var result = JSON.createObjectNode();
        var listener = result.putObject("listener");
        listener.put("bindScope", source.at("/listener/bindScope").textValue());
        for (String key : List.of("port", "maxThreads", "maxConnections", "connectionTimeoutMs"))
            listener.put(key, source.path("listener").path(key).intValue());
        var rate = result.putObject("rateLimit").put("enabled", source.at("/rateLimit/enabled").booleanValue());
        if (source.path("rateLimit").has("revision")) {
            for (String key : List.of("revision", "requestsPerSecond"))
                rate.put(key, source.path("rateLimit").path(key).intValue());
        }
        var limits = result.putObject("limits");
        for (String key : List.of("timeoutMs", "maxResponseBytes", "maxCatalogTools"))
            limits.put(key, source.path("limits").path(key).intValue());
        var access = result.putObject("access");
        for (String key : List.of("exactEndpointMatch", "httpsOnlyWithLoopbackException",
                "followRedirects", "platformAuthentication", "readOnlyApprovalRequired", "scopedBindings"))
            access.put(key, source.path("access").path(key).booleanValue());
        var endpoints = result.putArray("endpoints");
        // Distinct approved paths may have the same redacted address. Keep each tool list separate.
        for (var entry : source.path("endpoints")) {
            var address = entry.path("endpoint").textValue();
            validateAddress(address);
            var tools = endpoints.addObject().put("endpoint", address).putArray("tools");
            for (var tool : entry.path("tools")) tools.add(tool.textValue());
        }
        return result.put("approvedHttpToolCount", source.path("approvedHttpToolCount").intValue());
    }

    private static void validateAddress(String address) {
        try {
            var uri = URI.create(address);
            if (uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535) return;
        } catch (IllegalArgumentException invalid) {
            // URI parse errors contain the original endpoint, which must not be returned.
        }
        throw fail(503, "MCP_GATEWAY_UNAVAILABLE");
    }
}
