package io.agentstudio.mcp.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.contracts.PrivateFiles;
import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.http.McpService;
import io.agentstudio.mcp.storage.JdbcLedger;

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/** Read and validate a single configuration before creating journals or an HTTP listener. */
public final class McpConfiguration {
    private static final Set<String> ENV_KEYS = Set.of(
            "STUDIO_ENV", "STUDIO_MCP_CONFIG_FILE", "STUDIO_MCP_BIND_ADDRESS", "STUDIO_MCP_PORT",
            "STUDIO_MCP_STORAGE_DIRECTORY", "STUDIO_MCP_STORAGE_BACKEND", "STUDIO_MCP_MIGRATION_SHA256",
            "STUDIO_MCP_JDBC_URL", "STUDIO_MCP_JDBC_USER", "STUDIO_MCP_JDBC_PASSWORD", "STUDIO_MCP_NODE_ID");

    private final McpSettings settings;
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
    private final java.util.function.Supplier<JdbcLedger> ledger;

    public static McpConfiguration load(Map<String, String> env) throws Exception {
        McpSettings bound = McpSettings.fromOverrides(env);
        return loadWithSettings(bound, env);
    }

    public static McpConfiguration load(ConfigurableEnvironment environment) throws Exception {
        McpSettings bound = McpSettings.load(environment);
        Map<String, String> env = extractRawEnvironment(environment);
        return loadWithSettings(bound, env);
    }

    private static McpConfiguration loadWithSettings(McpSettings bound, Map<String, String> env)
            throws Exception {
        var file = env.get("STUDIO_MCP_CONFIG_FILE");
        JsonNode config;
        if (file == null || file.isBlank()) {
            if (bound.storageDirectory() == null || bound.storageDirectory().isBlank()) {
                throw invalid("STUDIO_MCP_CONFIG_FILE");
            }
            config = new ObjectMapper().createObjectNode();
        } else {
            try {
                var path = Path.of(file);
                PrivateFiles.requireFile(path);
                try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    config = new ObjectMapper().readTree(stream);
                }
            } catch (IOException | java.nio.file.InvalidPathException e) {
                // Jackson exceptions can contain excerpts from the credential document.
                throw invalid("STUDIO_MCP_CONFIG_FILE");
            }
            if (config == null || !config.isObject()) throw invalid("document");
        }
        return new McpConfiguration(bound, config, env);
    }

    private static Map<String, String> extractRawEnvironment(ConfigurableEnvironment environment) {
        Map<String, String> values = new HashMap<>();
        for (var source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> available)) continue;
            for (String key : available.getPropertyNames()) {
                if (values.containsKey(key)) continue;
                if (ENV_KEYS.contains(key) || key.startsWith("STUDIO_MCP_UPSTREAM_")) {
                    Object value = available.getProperty(key);
                    if (value != null) values.put(key, value.toString());
                }
            }
        }
        return values;
    }

    private McpConfiguration(McpSettings bound, JsonNode config, Map<String, String> env) {
        this.settings = bound;
        var dbSettings = new HashMap<String, String>();
        for (var name : List.of("STUDIO_ENV", "STUDIO_MCP_STORAGE_BACKEND", "STUDIO_MCP_MIGRATION_SHA256",
                "STUDIO_MCP_JDBC_URL", "STUDIO_MCP_JDBC_USER", "STUDIO_MCP_JDBC_PASSWORD", "STUDIO_MCP_NODE_ID")) {
            if (env.containsKey(name)) dbSettings.put(name, env.get(name));
        }
        var dbCfg = bound.db();
        var poolOptions = new JdbcLedger.PoolOptions(
                dbCfg.poolSize(),
                dbCfg.minIdle(),
                dbCfg.connectionTimeoutMs(),
                dbCfg.validationTimeoutMs(),
                dbCfg.idleTimeoutMs(),
                dbCfg.maxLifetimeMs(),
                dbCfg.initializationFailTimeoutMs(),
                dbCfg.socketTimeoutMs(),
                dbCfg.statementTimeoutSeconds(),
                dbCfg.maxPageSize(),
                dbCfg.insertBatch());
        ledger = () -> JdbcLedger.open(dbSettings, poolOptions);
        address = required(bound.bindAddress(), "STUDIO_MCP_BIND_ADDRESS");
        String portRaw = env.containsKey("STUDIO_MCP_PORT")
                ? env.get("STUDIO_MCP_PORT")
                : config.path("port").asText(String.valueOf(bound.port()));
        port = number(portRaw, 65535, "port");
        timeout = Duration.ofMillis(
                number(config.path("timeoutMs").asText(String.valueOf(bound.timeoutMs())), 30000, "timeoutMs"));
        String storageDir = env.get("STUDIO_MCP_STORAGE_DIRECTORY");
        if (storageDir == null || storageDir.isBlank()) {
            storageDir = config.path("storageDirectory").asText(null);
        }
        if (storageDir == null || storageDir.isBlank()) {
            storageDir = bound.storageDirectory();
        }
        storage = Path.of(required(storageDir, "storageDirectory")).toAbsolutePath();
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

    public int port() {
        return port;
    }

    Path storage() {
        return storage;
    }

    public McpSettings settings() {
        return settings;
    }

    public McpService createService() throws Exception {
        var database = ledger.get();
        try {
            var gateway = new Gateway(
                    endpoints,
                    timeout,
                    upstream,
                    storage.resolve("operations"),
                    database,
                    Duration.ofMillis(settings.http().connectTimeoutMs()));
            var listener = settings.listener();
            var service = new McpService(
                    address,
                    port,
                    gateway,
                    principals,
                    storage,
                    listener.maxThreads(),
                    listener.maxConnections(),
                    listener.connectionTimeoutMs(),
                    settings.maxRequestBytes());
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
        if (value == null || !value.matches("[0-9]{1,5}")) throw invalid(name);
        int parsed = Integer.parseInt(value);
        if (parsed < 1 || parsed > max) throw invalid(name);
        return parsed;
    }
}
