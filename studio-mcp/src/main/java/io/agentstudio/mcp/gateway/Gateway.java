package io.agentstudio.mcp.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import io.agentstudio.mcp.audit.OperationJournal;
import io.agentstudio.mcp.identity.ResourceTestScope;
import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.protocol.ToolPayloads;
import io.agentstudio.mcp.storage.GatewayRateLimit;
import io.agentstudio.mcp.storage.JdbcLedger;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;


/** SDK protocol adapter. No Agent loop and no direct access to platform tables. */
public final class Gateway {
    static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int MAX_CATALOG_TOOLS = 128;
    private static final HttpClient.Redirect REDIRECTS = HttpClient.Redirect.NEVER;

    public record Scope(String tenantId, String workspaceId, String applicationId) {
        public Scope {
            if (tenantId == null
                    || workspaceId == null
                    || applicationId == null
                    || tenantId.isBlank()
                    || workspaceId.isBlank()
                    || applicationId.isBlank()) throw new McpFailure("INVALID_SCOPE");
        }
    }

    /**
     * Operator digest includes effective inherited authentication references, never secret values.
     */
    public static String httpToolApprovalDigest(
            com.fasterxml.jackson.databind.JsonNode source, String toolName) {
        var descriptor = new ToolSources.Source(source);
        for (var tool : source.path("tools"))
            if (tool.path("name").asText().equals(toolName))
                return HttpToolAdapter.digest(ToolSources.effective(descriptor, tool));
        throw new McpFailure("TOOL_NOT_IN_CATALOG");
    }

    public record Catalog(List<McpSchema.Tool> tools, String hash) {}

    public record Binding(
            Scope scope,
            String connectionId,
            String revision,
            URI endpoint,
            String credentialRef,
            Catalog catalog,
            Set<String> approvedTools,
            ToolSources.Source source) {
        public Binding(
                Scope scope,
                String connectionId,
                String revision,
                URI endpoint,
                String credentialRef,
                Catalog catalog,
                Set<String> approvedTools) {
            this(
                    scope,
                    connectionId,
                    revision,
                    endpoint,
                    credentialRef,
                    catalog,
                    approvedTools,
                    null);
        }
    }

    private static final ObjectMapper JSON =
            new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final Set<URI> allowedEndpoints;
    private final Duration timeout;
    /** Only operators can grant a named upstream credential to one exact binding scope and URI. */
    public record CredentialGrant(Scope scope, URI endpoint, String reference) {}

    private final Map<CredentialGrant, String> credentials;
    private final OperationJournal journal;
    private final JdbcLedger ledger;
    private final GatewayRateLimit rateLimit;
    public JdbcLedger ledger() { return ledger; }
    public final ToolSources sources;

    public Gateway(Set<URI> allowedEndpoints, Duration timeout, java.nio.file.Path journal) {
        this(allowedEndpoints, timeout, Map.of(), journal);
    }

    public Gateway(
            Set<URI> allowedEndpoints,
            Duration timeout,
            Map<CredentialGrant, String> credentials,
            java.nio.file.Path journal) {
        this(allowedEndpoints, timeout, credentials, journal, null);
    }

    public Gateway(Set<URI> allowedEndpoints, Duration timeout, Map<CredentialGrant,String> credentials,
                   java.nio.file.Path journal, JdbcLedger ledger) {
        this(allowedEndpoints, timeout, credentials, journal, ledger, Duration.ofSeconds(3));
    }

    public Gateway(Set<URI> allowedEndpoints, Duration timeout, Map<CredentialGrant,String> credentials,
                   java.nio.file.Path journal, JdbcLedger ledger, Duration httpConnectTimeout) {
        this(allowedEndpoints, timeout, credentials, journal, ledger, httpConnectTimeout, java.time.Clock.systemUTC());
    }

    Gateway(Set<URI> allowedEndpoints, Duration timeout, Map<CredentialGrant, String> credentials,
            java.nio.file.Path journal, JdbcLedger ledger, Duration httpConnectTimeout, java.time.Clock clock) {
        this.ledger = ledger;
        if (timeout.isNegative()
                || timeout.isZero()
                || timeout.compareTo(Duration.ofSeconds(30)) > 0)
            throw new McpFailure("INVALID_TIMEOUT");
        this.allowedEndpoints = Set.copyOf(allowedEndpoints);
        this.timeout = timeout;
        this.credentials = Map.copyOf(credentials);
        this.journal = new OperationJournal(journal, ledger, "runtime");
        this.rateLimit = new GatewayRateLimit(ledger, journal, clock);
        this.sources = new ToolSources(this, this.allowedEndpoints, httpConnectTimeout);
        for (URI endpoint : allowedEndpoints) {
            if (endpoint.getHost() == null
                    || endpoint.getUserInfo() != null
                    || endpoint.getFragment() != null
                    || endpoint.getQuery() != null
                    || endpoint.getRawPath().startsWith("//")
                    || !endpoint.equals(endpoint.normalize())
                    || !(endpoint.getScheme().equals("https")
                            || endpoint.getScheme().equals("http")
                                    && endpoint.getHost().equals("127.0.0.1")))
                throw new McpFailure("UNSAFE_ENDPOINT");
        }
    }

    public GatewayRateLimit.Policy configureRateLimit(int revision, int rate) {
        return rateLimit.configure(revision, rate);
    }

    public record EndpointPolicy(String endpoint, List<String> tools) {}

    /** Project only effective endpoints. Grants for unlisted URIs are not usable. */
    public Map<String, Object> managementPolicy(Map<URI, Set<String>> policies) {
        var endpoints = new ArrayList<EndpointPolicy>();
        for (URI uri : allowedEndpoints) {
            var tools = policies.getOrDefault(uri, Set.of()).stream()
                    .filter(ToolPayloads::validToolName)
                    .sorted()
                    .toList();
            endpoints.add(new EndpointPolicy(displayEndpoint(uri), tools));
        }
        // Two distinct private routes can have the same display name. Never union their grants.
        endpoints.sort(Comparator.comparing(EndpointPolicy::endpoint)
                .thenComparing(row -> String.join(",", row.tools())));
        return Map.of(
                "rateLimit", rateLimit.current().snapshot(),
                "limits", Map.of(
                        "timeoutMs", timeout.toMillis(),
                        "maxResponseBytes", MAX_RESPONSE_BYTES,
                        "maxCatalogTools", MAX_CATALOG_TOOLS),
                "access", Map.of(
                        "exactEndpointMatch", true,
                        "httpsOnlyWithLoopbackException", true,
                        "followRedirects", REDIRECTS != HttpClient.Redirect.NEVER,
                        "platformAuthentication", true,
                        "readOnlyApprovalRequired", true,
                        "scopedBindings", true),
                "endpoints", endpoints,
                "approvedHttpToolCount", sources.approvedHttpToolCount());
    }

    private static String displayEndpoint(URI uri) {
        // Path segments may contain an upstream key or tenant identifier, including encoded data.
        String path = switch (uri.getRawPath()) {
            case "", "/", "/mcp", "/mcp/" -> uri.getRawPath();
            default -> "/***";
        };
        String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
        String host = uri.getHost();
        String display = uri.getScheme() + "://" + host + port + path;
        // A zone-qualified IPv6 literal could expose a local interface name.
        if (!host.matches("[A-Za-z0-9.-]+|\\[[0-9a-fA-F:]+\\]")
                || uri.getPort() > 65535
                || display.length() > 2048)
            throw new McpFailure("MCP_POLICY_UNAVAILABLE");
        return display;
    }

    HttpToolAdapter.SecretHeader credential(Scope scope, URI endpoint, String reference) {
        if (reference == null) return null;
        if (!reference.matches("[A-Z][A-Z0-9_]{0,63}"))
            throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
        String secret = credentials.get(new CredentialGrant(scope, endpoint, reference));
        if (secret == null || !secret.matches("[A-Za-z0-9._~+/-]+=*"))
            throw new McpFailure("CREDENTIAL_UNAVAILABLE");
        return new HttpToolAdapter.SecretHeader("Authorization", "Bearer " + secret);
    }

    McpSyncClient connectSource(URI endpoint, HttpToolAdapter.SecretHeader override) {
        if (!allowedEndpoints.contains(endpoint)) throw new McpFailure("ENDPOINT_NOT_ALLOWED");
        var request = HttpRequest.newBuilder().timeout(timeout);
        if (override != null) request.header(override.name(), override.value());
        var transport =
                HttpClientStreamableHttpTransport.builder(endpoint.resolve("/").toString())
                        .endpoint(endpoint.getRawPath())
                        .resumableStreams(false)
                        .openConnectionOnStartup(false)
                        .clientBuilder(
                                HttpClient.newBuilder()
                                        .followRedirects(REDIRECTS)
                                        .proxy(new DirectProxy()))
                        .requestBuilder(request)
                        .connectTimeout(timeout)
                        .maxResponseSize(MAX_RESPONSE_BYTES)
                        .build();
        var client = McpClient.sync(transport).requestTimeout(timeout).build();
        try {
            client.initialize();
            return client;
        } catch (RuntimeException e) {
            client.close();
            throw new McpFailure("MCP_CONNECT_FAILED");
        }
    }

    public Catalog discover(URI endpoint, String credentialRef) {
        return discover(null, endpoint, credentialRef);
    }

    public Catalog discover(Scope scope, URI endpoint, String credentialRef) {
        var header = credential(scope, endpoint, credentialRef);
        var client = connectSource(endpoint, header);
        try {
            return catalog(client, header);
        } finally {
            client.close();
        }
    }

    Catalog catalog(McpSyncClient client, HttpToolAdapter.SecretHeader header) {
        var tools = new ArrayList<McpSchema.Tool>();
        var cursors = new HashSet<String>();
        String cursor = null;
        do {
            var page = cursor == null ? client.listTools() : client.listTools(cursor);
            tools.addAll(page.tools());
            cursor = page.nextCursor();
            if (tools.size() > MAX_CATALOG_TOOLS || cursor != null && !cursors.add(cursor))
                throw new McpFailure("CATALOG_LIMIT");
        } while (cursor != null);
        tools.sort(Comparator.comparing(McpSchema.Tool::name));
        if (tools.stream().map(McpSchema.Tool::name).distinct().count() != tools.size())
            throw new McpFailure("DUPLICATE_TOOL");
        if (header != null) header.rejectEcho(JSON.valueToTree(tools));
        return new Catalog(List.copyOf(tools), hash(tools));
    }

    public Binding approve(
            Scope scope,
            String id,
            String revision,
            URI endpoint,
            String credentialRef,
            Catalog catalog,
            Set<String> approvedTools) {
        if (id == null
                || !id.matches("[A-Za-z0-9_-]{1,64}")
                || revision == null
                || !revision.matches("[1-9][0-9]{0,19}")) throw new McpFailure("INVALID_BINDING");
        if (!allowedEndpoints.contains(endpoint)) throw new McpFailure("ENDPOINT_NOT_ALLOWED");
        var names =
                catalog.tools().stream()
                        .map(McpSchema.Tool::name)
                        .collect(java.util.stream.Collectors.toSet());
        if (approvedTools.isEmpty() || !names.containsAll(approvedTools))
            throw new McpFailure("TOOL_NOT_IN_CATALOG");
        return new Binding(
                scope, id, revision, endpoint, credentialRef, catalog, Set.copyOf(approvedTools));
    }

    public McpSchema.CallToolResult call(
            Scope caller,
            Binding binding,
            String operationId,
            String tool,
            Map<String, Object> arguments) {
        if (!caller.equals(binding.scope())) throw new McpFailure("FORBIDDEN_SCOPE");
        if (!binding.approvedTools().contains(tool)) throw new McpFailure("TOOL_NOT_AUTHORIZED");
        if (operationId == null || !operationId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new McpFailure("INVALID_OPERATION_ID");
        var selected =
                binding.catalog().tools().stream()
                        .filter(t -> t.name().equals(tool))
                        .findFirst()
                        .orElseThrow(() -> new McpFailure("TOOL_NOT_IN_CATALOG"));
        var schema =
                com.networknt.schema.SchemaRegistry.withDefaultDialect(
                                com.networknt.schema.SpecificationVersion.DRAFT_2020_12)
                        .getSchema(JSON.valueToTree(selected.inputSchema()));
        if (!schema.validate(JSON.valueToTree(arguments)).isEmpty())
            throw new McpFailure("INVALID_TOOL_ARGUMENTS");
        if (binding.source() != null) {
            String
                    key =
                            hash(
                                    List.of(
                                            caller,
                                            binding.connectionId(),
                                            binding.revision(),
                                            operationId)),
                    fingerprint =
                            hash(
                                    List.of(
                                            binding.source(),
                                            binding.catalog().hash(),
                                            binding.approvedTools().stream().sorted().toList(),
                                            tool,
                                            arguments));
            var replay = journal.replay(key, fingerprint);
            if (replay != null) return replay;
            rateLimit.acquire();
            if (sources.isHttp(binding.source())) {
                if (!sources.discover(binding.source()).hash().equals(binding.catalog().hash()))
                    throw new McpFailure("CATALOG_DRIFT");
                return journal.execute(
                        key,
                        fingerprint,
                        Map.of("scope", caller, "operationId", operationId, "tool", tool),
                        () -> {},
                        () -> sources.callHttpPrevalidated(binding.source(), tool, arguments));
            }
            try (var remote = sources.openVerifiedRemote(binding.source(), binding.catalog().hash())) {
                return journal.execute(
                        key,
                        fingerprint,
                        Map.of("scope", caller, "operationId", operationId, "tool", tool),
                        () -> {},
                        () -> remote.callTool(tool, arguments));
            }
        }
        String key = hash(List.of(caller, binding.connectionId(), binding.revision(), operationId));
        String fingerprint = hash(List.of(binding, tool, arguments));
        var header = credential(caller, binding.endpoint(), binding.credentialRef());
        var replay = journal.replay(key, fingerprint);
        if (replay != null) {
            if (header != null) header.rejectEcho(JSON.valueToTree(replay));
            return replay;
        }
        rateLimit.acquire();
        var client = connectSource(binding.endpoint(), header);
        try {
            if (!catalog(client, header).hash().equals(binding.catalog().hash()))
                throw new McpFailure("CATALOG_DRIFT");
            var result = journal.execute(
                    key,
                    fingerprint,
                    Map.of("scope", caller, "operationId", operationId, "tool", tool),
                    () -> {},
                    () -> {
                        var called = client.callTool(
                                McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
                        if (header != null) header.rejectEcho(JSON.valueToTree(called));
                        return called;
                    });
            if (header != null) header.rejectEcho(JSON.valueToTree(result));
            return result;
        } finally {
            client.close();
        }
    }

    /** Reuses the SDK and durable journal, with a separate non-application identity. */
    public McpSchema.CallToolResult testCall(
            ResourceTestScope scope,
            ManagementBinding binding,
            String operationId,
            String tool,
            Map<String, Object> arguments,
            OperationJournal tests,
            Runnable onStart) {
        var record = testCallReceipt(scope, binding, operationId, tool, arguments, tests, onStart);
        try {
            return JSON.treeToValue(record.path("result"), McpSchema.CallToolResult.class);
        } catch (Exception e) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    public com.fasterxml.jackson.databind.JsonNode testCallReceipt(
            ResourceTestScope scope,
            ManagementBinding binding,
            String operationId,
            String tool,
            Map<String, Object> arguments,
            OperationJournal tests,
            Runnable onStart) {
        if (!scope.equals(binding.scope())) throw new McpFailure("FORBIDDEN_SCOPE");
        if (!binding.approvedTools().contains(tool)) throw new McpFailure("TOOL_NOT_AUTHORIZED");
        if (operationId == null || !operationId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new McpFailure("INVALID_OPERATION_ID");
        var selected =
                binding.catalog().tools().stream()
                        .filter(t -> t.name().equals(tool))
                        .findFirst()
                        .orElseThrow(() -> new McpFailure("TOOL_NOT_IN_CATALOG"));
        var schema =
                com.networknt.schema.SchemaRegistry.withDefaultDialect(
                                com.networknt.schema.SpecificationVersion.DRAFT_2020_12)
                        .getSchema(JSON.valueToTree(selected.inputSchema()));
        if (arguments == null || !schema.validate(JSON.valueToTree(arguments)).isEmpty())
            throw new McpFailure("INVALID_TOOL_ARGUMENTS");
        String key = hash(operationId),
                fingerprint =
                        hash(
                                List.of(
                                        scope,
                                        binding.endpoint().toString(),
                                        binding.catalog().hash(),
                                        binding.approvedTools().stream().sorted().toList(),
                                        binding.source() == null ? "legacy" : binding.source(),
                                        tool,
                                        arguments));
        // A retry reads the original receipt before any upstream connection or discovery.
        var prior = tests.replayRecord(key, fingerprint);
        if (prior != null) return prior;
        rateLimit.acquire();
        Map<String, Object> metadata = Map.of(
                "scope", scope,
                "operationId", operationId,
                "tool", tool,
                "catalogHash", binding.catalog().hash(),
                "arguments", arguments);
        if (binding.source() != null) {
            if (sources.isHttp(binding.source())) {
                if (!sources.discover(binding.source()).hash().equals(binding.catalog().hash()))
                    throw new McpFailure("CATALOG_DRIFT");
                return tests.executeRecord(
                        key, fingerprint, metadata, onStart,
                        () -> sources.callHttpPrevalidated(binding.source(), tool, arguments));
            }
            try (var remote = sources.openVerifiedRemote(binding.source(), binding.catalog().hash())) {
                return tests.executeRecord(
                        key, fingerprint, metadata, onStart,
                        () -> remote.callTool(tool, arguments));
            }
        }
        var client = connectSource(binding.endpoint(), null);
        try {
            if (!catalog(client, null).hash().equals(binding.catalog().hash()))
                throw new McpFailure("CATALOG_DRIFT");
            return tests.executeRecord(
                    key,
                    fingerprint,
                    metadata,
                    onStart,
                    () ->
                            client.callTool(
                                    McpSchema.CallToolRequest.builder(tool)
                                            .arguments(arguments)
                                            .build()));
        } finally {
            client.close();
        }
    }

    public static String hash(Object value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            JSON.writeValueAsBytes(
                                                    JSON.convertValue(value, Object.class))));
        } catch (Exception e) {
            throw new McpFailure("INVALID_JSON");
        }
    }

    private static final class DirectProxy extends java.net.ProxySelector {
        @Override
        public List<java.net.Proxy> select(URI uri) {
            return List.of(java.net.Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, java.net.SocketAddress address, java.io.IOException e) {}
    }
}
