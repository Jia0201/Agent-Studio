package io.agentstudio.mcp.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.http.McpService;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** Read and validate a single configuration before creating journals or an HTTP listener. */
public final class McpConfiguration {
    private final String address;
    private final int port;
    private final Path storage;
    private final Duration timeout;
    private final Set<URI> endpoints = new HashSet<>();
    private final List<McpService.Principal> principals = new ArrayList<>();
    private final Map<URI, Set<String>> policies = new HashMap<>();
    private final Map<Gateway.CredentialGrant, String> upstream = new HashMap<>();
    private final Set<String> approvals = new HashSet<>();
    private final String serviceToken;
    private final java.util.function.Supplier<io.agentstudio.mcp.storage.JdbcLedger> ledger;

    public static McpConfiguration load(Map<String, String> env) throws Exception {
        var file = required(env.get("STUDIO_MCP_CONFIG_FILE"), "STUDIO_MCP_CONFIG_FILE");
        var config = new ObjectMapper().readTree(Path.of(file).toFile());
        if (config == null || !config.isObject()) throw invalid("document");
        return new McpConfiguration(config, env);
    }

    private McpConfiguration(JsonNode config, Map<String, String> env) {
        var settings = new HashMap<String, String>();
        for (var name : List.of("STUDIO_ENV", "STUDIO_MCP_STORAGE_BACKEND", "STUDIO_MCP_MIGRATION_SHA256",
                "STUDIO_MCP_JDBC_URL", "STUDIO_MCP_JDBC_USER", "STUDIO_MCP_JDBC_PASSWORD", "STUDIO_MCP_NODE_ID"))
            if (env.containsKey(name)) settings.put(name, env.get(name));
        ledger = () -> io.agentstudio.mcp.storage.JdbcLedger.open(settings);
        address =
                required(
                        env.getOrDefault("STUDIO_MCP_BIND_ADDRESS", "127.0.0.1"),
                        "STUDIO_MCP_BIND_ADDRESS");
        port =
                number(
                        env.getOrDefault("STUDIO_MCP_PORT", config.path("port").asText("18105")),
                        65535,
                        "port");
        timeout =
                Duration.ofMillis(
                        number(config.path("timeoutMs").asText("10000"), 30000, "timeoutMs"));
        storage =
                Path.of(
                                required(
                                        env.getOrDefault(
                                                "STUDIO_MCP_STORAGE_DIRECTORY",
                                                config.path("storageDirectory").asText(null)),
                                        "storageDirectory"))
                        .toAbsolutePath();
        for (var endpoint : array(config, "allowedEndpoints"))
            endpoints.add(URI.create(required(endpoint.textValue(), "allowedEndpoints")));
        serviceToken =
                config.hasNonNull("platformServiceToken")
                        ? required(
                                config.get("platformServiceToken").textValue(),
                                "platformServiceToken")
                        : null;
        if (serviceToken != null && serviceToken.length() < 32)
            throw invalid("platformServiceToken");
        var tokens = new HashSet<String>();
        if (serviceToken != null) tokens.add(serviceToken);
        for (var item : array(config, "principals")) {
            var token = required(item.path("token").textValue(), "principals.token");
            if (!tokens.add(token)) throw invalid("duplicate credential");
            principals.add(
                    new McpService.Principal(
                            token,
                            item.path("role").asText(),
                            new Gateway.Scope(
                                    item.path("tenantId").textValue(),
                                    item.path("workspaceId").textValue(),
                                    item.path("applicationId").textValue())));
        }
        for (var grant : array(config, "approvedCredentialBindings")) {
            var endpoint = URI.create(required(grant.path("endpoint").textValue(), "endpoint"));
            var ref = required(grant.path("credentialRef").textValue(), "credentialRef");
            if (!endpoints.contains(endpoint) || !ref.matches("[A-Z][A-Z0-9_]{0,63}"))
                throw invalid("approvedCredentialBindings");
            var scope = new Gateway.Scope(
                    grant.path("tenantId").textValue(), grant.path("workspaceId").textValue(),
                    grant.path("applicationId").textValue());
            // The scope, exact destination and variable namespace all come from operator config.
            var value = required(env.get("STUDIO_MCP_UPSTREAM_" + ref), "upstream credential");
            if (tokens.contains(value) || !value.matches("[A-Za-z0-9._~+/-]+=*")
                    || upstream.putIfAbsent(new Gateway.CredentialGrant(scope, endpoint, ref), value) != null)
                throw invalid("approvedCredentialBindings");
        }
        if (config.has("approvedReadOnlyPolicies")
                && !config.get("approvedReadOnlyPolicies").isObject())
            throw invalid("approvedReadOnlyPolicies");
        config.path("approvedReadOnlyPolicies")
                .fields()
                .forEachRemaining(
                        e -> {
                            if (!e.getValue().isArray()) throw invalid("approvedReadOnlyPolicies");
                            var names = new HashSet<String>();
                            for (var name : e.getValue())
                                names.add(required(name.textValue(), "approvedReadOnlyPolicies"));
                            policies.put(URI.create(e.getKey()), Set.copyOf(names));
                        });
        for (var digest : array(config, "approvedHttpToolDigests")) {
            if (!digest.isTextual() || !digest.asText().matches("[a-f0-9]{64}"))
                throw invalid("approvedHttpToolDigests");
            approvals.add(digest.asText());
        }
    }

    public String address() {
        return address;
    }

    int port() {
        return port;
    }

    Path storage() {
        return storage;
    }

    public McpService createService() throws Exception {
        var database = ledger.get();
        try {
            var gateway = new Gateway(endpoints, timeout, upstream, storage.resolve("operations"), database);
            var service = new McpService(address, port, gateway, principals, storage);
            if (serviceToken != null) service.platformIdentity(serviceToken, policies);
            return service.httpToolPolicies(approvals);
        } catch (Exception failure) {
            if (database != null) database.close();
            throw failure;
        }
    }

    private static IllegalArgumentException invalid(String name) {
        return new IllegalArgumentException("Invalid MCP configuration field " + name);
    }

    private static JsonNode array(JsonNode config, String name) {
        var value = config.path(name);
        if (!value.isMissingNode() && !value.isArray()) throw invalid(name);
        return value;
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) throw invalid(name);
        return value;
    }

    private static int number(String value, int max, String name) {
        if (!value.matches("[0-9]{1,5}")) throw invalid(name);
        int parsed = Integer.parseInt(value);
        if (parsed < 1 || parsed > max) throw invalid(name);
        return parsed;
    }
}
