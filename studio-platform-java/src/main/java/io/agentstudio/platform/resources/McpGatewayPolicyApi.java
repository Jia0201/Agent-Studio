package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.transport.HttpApi;

import java.io.IOException;
import java.net.URI;
import java.util.List;

/** Only platform administrators can inspect the shared gateway's live policy. */
public record McpGatewayPolicyApi(PlatformMcpManagement management) {
    private static final ContractValidator POLICY =
            new ContractValidator("mcp-gateway-policy.v1.schema.json");

    public HttpApi.Result handle(HttpExchange exchange, Accounts.Actor actor) throws IOException {
        if (!"/api/studio/mcp-gateway/policy".equals(exchange.getRequestURI().getPath())) return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (!actor.platformAdmin()) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
        actor.memberPrincipal();
        if (!"GET".equals(exchange.getRequestMethod())) throw fail(405, "METHOD_NOT_ALLOWED");
        if (exchange.getRequestURI().getRawQuery() != null || exchange.getRequestBody().read() != -1)
            throw fail(400, "INVALID_REQUEST");
        return HttpApi.ok(policy());
    }

    ObjectNode policy() {
        if (management == null) throw fail(503, "MCP_GATEWAY_UNAVAILABLE");
        var source = management.policy();
        if (!POLICY.valid(source)) throw fail(503, "MCP_GATEWAY_UNAVAILABLE");
        var result = JSON.createObjectNode();
        var listener = result.putObject("listener");
        listener.put("bindScope", source.at("/listener/bindScope").textValue());
        for (String key : List.of("port", "maxThreads", "maxConnections", "connectionTimeoutMs"))
            listener.put(key, source.path("listener").path(key).intValue());
        result.putObject("rateLimit").put("enabled", source.at("/rateLimit/enabled").booleanValue());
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
