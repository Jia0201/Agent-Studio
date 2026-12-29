package io.agentstudio.mcp.http;

import com.fasterxml.jackson.databind.*;

import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.protocol.ToolPayloads;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;

import jakarta.servlet.http.*;

import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.AbstractProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Independently hosted MCP management API and SDK protocol server. */
public final class McpService extends HttpServlet implements AutoCloseable {
    public record Principal(
            String token, String role, Gateway.Scope scope, String connectionId, String revision) {
        public Principal(String token, String role, Gateway.Scope scope) {
            this(token, role, scope, null, null);
        }

        public Principal {
            if (!Set.of("admin", "consumer").contains(role) || token.length() < 16)
                throw new IllegalArgumentException("Invalid principal");
        }

        @Override public String toString() {
            return "Principal[role=" + role + ", token=REDACTED]";
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(McpService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_MAX_THREADS = 16;
    private static final int DEFAULT_MAX_CONNECTIONS = 64;
    private static final int DEFAULT_CONNECTION_TIMEOUT_MS = 10000;
    private static final int DEFAULT_MAX_REQUEST_BYTES = 1_048_576;

    private final Tomcat tomcat = new Tomcat();
    private final Gateway gateway;
    private final List<Principal> principals;
    private final Path storage;
    private final int maxRequestBytes;
    private volatile ServiceCapabilities capabilities;
    private final ManagementCalls management;
    private volatile Map<URI, Set<String>> approvedPolicies = Map.of();

    public McpService platformIdentity(
            String token, Map<URI, Set<String>> approvedReadOnlyPolicies) {
        capabilities = new ServiceCapabilities(token);
        var policies = new HashMap<URI, Set<String>>();
        approvedReadOnlyPolicies.forEach((k, v) -> policies.put(k, Set.copyOf(v)));
        approvedPolicies = Map.copyOf(policies);
        return this;
    }

    public McpService httpToolPolicies(Set<String> approvedDigests) {
        gateway.sources.approvals(approvedDigests);
        return this;
    }

    private final Map<String, HttpServletStatelessServerTransport> transports =
            new ConcurrentHashMap<>();

    public McpService(int port, Gateway gateway, List<Principal> principals, Path storage)
            throws Exception {
        this("127.0.0.1", port, gateway, principals, storage);
    }

    public McpService(
            String address, int port, Gateway gateway, List<Principal> principals, Path storage)
            throws Exception {
        this(
                address,
                port,
                gateway,
                principals,
                storage,
                DEFAULT_MAX_THREADS,
                DEFAULT_MAX_CONNECTIONS,
                DEFAULT_CONNECTION_TIMEOUT_MS,
                DEFAULT_MAX_REQUEST_BYTES);
    }

    public McpService(
            String address,
            int port,
            Gateway gateway,
            List<Principal> principals,
            Path storage,
            int maxThreads,
            int maxConnections,
            int connectionTimeoutMs,
            int maxRequestBytes)
            throws Exception {
        this.gateway = gateway;
        this.principals = List.copyOf(principals);
        this.storage = storage;
        this.maxRequestBytes = maxRequestBytes;
        if (principals.stream().map(Principal::token).distinct().count() != principals.size())
            throw new IllegalArgumentException("Duplicate credential");
        Files.createDirectories(
                storage,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        management = new ManagementCalls(gateway, storage.resolve("management-tests"));
        tomcat.setBaseDir(storage.resolve("tomcat").toString());
        tomcat.setPort(port);
        var connector = tomcat.getConnector();
        connector.setProperty("address", address);
        connector.setProperty("maxThreads", String.valueOf(maxThreads));
        connector.setProperty("maxConnections", String.valueOf(maxConnections));
        connector.setProperty("connectionTimeout", String.valueOf(connectionTimeoutMs));
        var context = tomcat.addContext("", storage.toString());
        var servlet = Tomcat.addServlet(context, "mcp-service", this);
        servlet.setAsyncSupported(true);
        context.addServletMappingDecoded("/*", "mcp-service");
    }

    public void start() throws Exception {
        tomcat.start();
    }

    public int port() {
        return tomcat.getConnector().getLocalPort();
    }

    private Map<String, Object> managementPolicy() {
        if (!(tomcat.getConnector().getProtocolHandler() instanceof AbstractProtocol<?> protocol))
            throw new McpFailure("MCP_POLICY_UNAVAILABLE");
        var address = protocol.getAddress();
        String scope = address == null || address.isAnyLocalAddress()
                ? "any" : address.isLoopbackAddress() ? "loopback" : "specific";
        var policy = new LinkedHashMap<>(gateway.managementPolicy(approvedPolicies));
        policy.put("listener", Map.of(
                "port", port(),
                "bindScope", scope,
                "maxThreads", protocol.getMaxThreads(),
                "maxConnections", protocol.getMaxConnections(),
                "connectionTimeoutMs", protocol.getConnectionTimeout()));
        return policy;
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response)
            throws java.io.IOException {
        String requestId = UUID.randomUUID().toString();
        response.setHeader("X-Request-ID", requestId);
        response.setHeader("Cache-Control", "no-store");
        try {
            String path = request.getRequestURI();
            if (path.equals("/healthz") && request.getMethod().equals("GET")) {
                reply(response, 200, Map.of("status", "up", "service", "studio-mcp"));
                return;
            }
            if (path.equals("/internal/v1/bindings") && request.getMethod().equals("POST")) {
                if (capabilities == null
                        || !capabilities.service(request.getHeader("Authorization"))) {
                    reply(response, 401, Map.of("error", "UNAUTHENTICATED"));
                    return;
                }
                reply(response, 200, register(body(request)));
                return;
            }
            if (path.equals("/internal/v1/credentials/revoke")
                    && request.getMethod().equals("POST")) {
                if (capabilities == null
                        || !capabilities.service(request.getHeader("Authorization"))) {
                    reply(response, 401, Map.of("error", "UNAUTHENTICATED"));
                    return;
                }
                var input = body(request);
                ToolPayloads.fields(input, "credentialId");
                gateway.sources.revoke(input.path("credentialId").asText());
                reply(response, 200, Map.of("revoked", true));
                return;
            }
            if (path.startsWith("/internal/v1/management/")) {
                if (capabilities == null
                        || !capabilities.service(request.getHeader("Authorization"))) {
                    reply(response, 401, Map.of("error", "UNAUTHENTICATED"));
                    return;
                }
                if (path.equals("/internal/v1/management/rate-limit")) {
                    if (!request.getMethod().equals("PUT")) {
                        response.setHeader("Allow", "PUT");
                        reply(response, 405, Map.of("error", "METHOD_NOT_ALLOWED"));
                        return;
                    }
                    if (request.getQueryString() != null) throw new McpFailure("INVALID_MANAGEMENT_REQUEST");
                    var update = body(request);
                    ToolPayloads.fields(update, "revision", "requestsPerSecond");
                    if (!update.path("revision").isInt() || !update.path("requestsPerSecond").isInt())
                        throw new McpFailure("INVALID_MCP_RATE_LIMIT");
                    var saved = gateway.configureRateLimit(
                            update.get("revision").intValue(), update.get("requestsPerSecond").intValue());
                    reply(response, 200, saved.snapshot());
                    return;
                }
                if (path.equals("/internal/v1/management/policy")) {
                    if (!request.getMethod().equals("GET")) {
                        response.setHeader("Allow", "GET");
                        reply(response, 405, Map.of("error", "METHOD_NOT_ALLOWED"));
                        return;
                    }
                    if (request.getQueryString() != null
                            || request.getContentLengthLong() > 0
                            || request.getHeader("Transfer-Encoding") != null)
                        throw new McpFailure("INVALID_MANAGEMENT_REQUEST");
                    reply(response, 200, managementPolicy());
                    return;
                }
                if (!request.getMethod().equals("POST")) {
                    reply(response, 405, Map.of("error", "METHOD_NOT_ALLOWED"));
                    return;
                }
                var input = body(request);
                Object result =
                        switch (path) {
                            case "/internal/v1/management/discover" ->
                                    management.discover(input, approvedPolicies);
                            case "/internal/v1/management/test-bindings" ->
                                    management.bind(input, approvedPolicies, capabilities);
                            case "/internal/v1/management/audit" -> management.query(input);
                            default -> throw new McpFailure("MANAGEMENT_ROUTE_NOT_FOUND");
                        };
                reply(response, 200, result);
                return;
            }
            if (path.matches("/v1/management-tests/[a-f0-9]{64}/calls")
                    && request.getMethod().equals("POST")) {
                var consumer =
                        capabilities == null
                                ? null
                                : capabilities.verifyTest(request.getHeader("Authorization"));
                if (consumer == null) {
                    reply(response, 401, Map.of("error", "UNAUTHENTICATED"));
                    return;
                }
                if (!path.equals("/v1/management-tests/" + consumer.bindingId() + "/calls"))
                    throw new McpFailure("FORBIDDEN_SCOPE");
                reply(response, 200, management.call(consumer, body(request), approvedPolicies));
                return;
            }
            Principal principal = authenticate(request.getHeader("Authorization"));
            if (principal == null) {
                reply(response, 401, Map.of("error", "UNAUTHENTICATED"));
                return;
            }
            if (path.equals("/v1/discover") && request.getMethod().equals("POST")) {
                requireRole(principal, "admin");
                var input = body(request);
                reply(
                        response,
                        200,
                        gateway.discover(
                                principal.scope(),
                                URI.create(input.path("endpoint").asText()), credential(input)));
                return;
            }
            if (path.equals("/v1/bindings") && request.getMethod().equals("POST")) {
                requireRole(principal, "admin");
                var input = body(request);
                var tools = new HashSet<String>();
                input.path("approvedReadOnlyTools").forEach(n -> tools.add(n.asText()));
                // Approval is an administrator assertion; upstream readOnlyHint is never authority.
                if (tools.isEmpty()) throw new McpFailure("READ_ONLY_APPROVAL_REQUIRED");
                URI endpoint = URI.create(input.path("endpoint").asText());
                var catalog = gateway.discover(principal.scope(), endpoint, credential(input));
                if (!catalog.hash().equals(input.path("catalogHash").asText()))
                    throw new McpFailure("CATALOG_DRIFT");
                var binding =
                        gateway.approve(
                                principal.scope(),
                                input.path("connectionId").asText(),
                                input.path("revision").asText(),
                                endpoint,
                                credential(input),
                                catalog,
                                tools);
                Path file =
                        bindingPath(principal.scope(), binding.connectionId(), binding.revision());
                if (gateway.ledger() != null) {
                    if (!gateway.ledger().bind("runtime", bindingKey(binding.scope(), binding.connectionId(), binding.revision()), binding))
                        throw new McpFailure("BINDING_VERSION_EXISTS");
                    reply(response, 201, binding);
                    return;
                }
                try {
                    Files.createFile(
                            file,
                            PosixFilePermissions.asFileAttribute(
                                    PosixFilePermissions.fromString("rw-------")));
                } catch (FileAlreadyExistsException e) {
                    throw new McpFailure("BINDING_VERSION_EXISTS");
                }
                Files.write(file, JSON.writeValueAsBytes(binding));
                reply(response, 201, binding);
                return;
            }
            String[] segments = path.split("/");
            Gateway.Binding pinned = null;
            if (principal.connectionId() != null) {
                String bindingPath =
                        "/v1/bindings/" + principal.connectionId() + "/" + principal.revision();
                if (!path.equals(bindingPath + "/calls")
                        && !path.equals(
                                "/mcp/" + principal.connectionId() + "/" + principal.revision()))
                    throw new McpFailure("FORBIDDEN_SCOPE");
                pinned = load(principal.scope(), principal.connectionId(), principal.revision());
                if (pinned.source() != null)
                    gateway.sources.approved(
                            pinned.source(), pinned.approvedTools(), approvedPolicies);
                else if (!approvedPolicies
                        .getOrDefault(pinned.endpoint(), Set.of())
                        .containsAll(pinned.approvedTools()))
                    throw new McpFailure("MCP_GATEWAY_APPROVAL_REQUIRED");
            }
            if (path.matches("/v1/bindings/[A-Za-z0-9_-]{1,64}/[1-9][0-9]{0,19}(/calls)?")) {
                var binding = pinned != null ? pinned : load(principal.scope(), segments[3], segments[4]);
                if (segments.length == 5 && request.getMethod().equals("GET")) {
                    requireRole(principal, "admin");
                    reply(response, 200, binding);
                    return;
                }
                if (segments.length == 6 && request.getMethod().equals("POST")) {
                    requireRole(principal, "consumer");
                    var input = body(request);
                    var args =
                            JSON.convertValue(
                                    input.path("arguments"),
                                    new com.fasterxml.jackson.core.type.TypeReference<
                                            Map<String, Object>>() {});
                    var result =
                            gateway.call(
                                    principal.scope(),
                                    binding,
                                    input.path("operationId").asText(),
                                    input.path("tool").asText(),
                                    args);
                    reply(response, 200, result);
                    return;
                }
            }
            if (path.matches("/mcp/[A-Za-z0-9_-]{1,64}/[1-9][0-9]{0,19}")) {
                requireRole(principal, "consumer");
                var binding = pinned != null ? pinned : load(principal.scope(), segments[2], segments[3]);
                String key =
                        Gateway.hash(
                                List.of(
                                        principal.scope(),
                                        binding.connectionId(),
                                        binding.revision()));
                var transport = transports.computeIfAbsent(key, unused -> transport(path, binding));
                transport.service(request, response);
                return;
            }
            reply(response, 404, Map.of("error", "NOT_FOUND"));
        } catch (McpFailure e) {
            int status =
                    switch (e.code) {
                        case "FORBIDDEN_ROLE",
                                "FORBIDDEN_SCOPE",
                                "TOOL_NOT_AUTHORIZED",
                                "ENDPOINT_NOT_ALLOWED",
                                "MCP_GATEWAY_APPROVAL_REQUIRED",
                                "HTTP_TOOL_APPROVAL_REQUIRED",
                                "CREDENTIAL_REVOKED" ->
                                403;
                        case "BINDING_NOT_FOUND",
                                "OPERATION_NOT_FOUND",
                                "MANAGEMENT_ROUTE_NOT_FOUND" ->
                                404;
                        case "MCP_RATE_LIMIT_CONFLICT",
                                "CATALOG_DRIFT",
                                "BINDING_VERSION_EXISTS",
                                "IDEMPOTENCY_CONFLICT",
                                "TOOL_RESULT_UNKNOWN" ->
                                409;
                        case "MCP_RATE_LIMITED" -> 429;
                        case "MCP_POLICY_UNAVAILABLE", "JOURNAL_UNAVAILABLE" -> 503;
                        default -> 400;
                    };
            if (status == 429) response.setHeader("Retry-After", "1");
            reply(response, status, Map.of("error", e.code));
        } catch (Exception e) {
            reply(response, 500, Map.of("error", "MCP_SERVICE_UNAVAILABLE"));
            LOG.error("mcp_error requestId={} type={}", requestId, e.getClass().getSimpleName());
        } finally {
            LOG.info("mcp_request requestId={} status={}", requestId, response.getStatus());
        }
    }

    private synchronized Object register(JsonNode input) throws Exception {
        var scope = JSON.treeToValue(input.path("scope"), Gateway.Scope.class);
        for (String id : List.of(scope.tenantId(), scope.workspaceId(), scope.applicationId()))
            if (!id.matches("[A-Za-z0-9_-]{1,64}")) throw new McpFailure("INVALID_SCOPE");
        var source =
                input.has("source")
                        ? gateway.sources.register(input.path("source"), input.path("credentials"))
                        : null;
        URI endpoint =
                source == null
                        ? URI.create(input.path("endpoint").asText())
                        : gateway.sources.endpoint(source);
        var tools = new HashSet<String>();
        input.path("approvedReadOnlyTools").forEach(n -> tools.add(n.asText()));
        if (tools.isEmpty()) throw new McpFailure("MCP_GATEWAY_APPROVAL_REQUIRED");
        if (source == null) {
            if (!approvedPolicies.getOrDefault(endpoint, Set.of()).containsAll(tools))
                throw new McpFailure("MCP_GATEWAY_APPROVAL_REQUIRED");
        } else gateway.sources.approved(source, tools, approvedPolicies);
        String connection = input.path("connectionId").asText(),
                revision = input.path("revision").asText();
        if (!connection.matches("[A-Za-z0-9_-]{1,64}") || !revision.matches("[1-9][0-9]{0,19}"))
            throw new McpFailure("INVALID_BINDING");
        var catalog =
                source == null
                        ? gateway.discover(endpoint, null)
                        : gateway.sources.discover(source);
        if (source != null
                && (!input.path("catalogHash").asText().matches("[a-f0-9]{64}")
                        || !input.path("catalogHash").asText().equals(catalog.hash())))
            throw new McpFailure("CATALOG_DRIFT");
        var names = new HashSet<String>();
        catalog.tools().forEach(t -> names.add(t.name()));
        if (!names.containsAll(tools)) throw new McpFailure("TOOL_NOT_IN_CATALOG");
        var binding =
                source == null
                        ? gateway.approve(
                                scope, connection, revision, endpoint, null, catalog, tools)
                        : new Gateway.Binding(
                                scope,
                                connection,
                                revision,
                                endpoint,
                                null,
                                catalog,
                                Set.copyOf(tools),
                                source);
        Path file = bindingPath(scope, connection, revision);
        if (gateway.ledger() != null) {
            if (!gateway.ledger().bind("runtime", bindingKey(scope, connection, revision), binding)) {
                var prior = load(scope, connection, revision);
                if (!Gateway.hash(prior).equals(Gateway.hash(binding)))
                    throw new McpFailure("BINDING_VERSION_EXISTS");
            }
        } else if (Files.exists(file)) {
            var prior = load(scope, connection, revision);
            if (!Gateway.hash(prior).equals(Gateway.hash(binding)))
                throw new McpFailure("BINDING_VERSION_EXISTS");
        } else {
            Path temp =
                    Files.createTempFile(
                            storage,
                            "binding-",
                            ".tmp",
                            PosixFilePermissions.asFileAttribute(
                                    PosixFilePermissions.fromString("rw-------")));
            try {
                Files.write(temp, JSON.writeValueAsBytes(binding));
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return Map.of(
                "connectionId",
                connection,
                "revision",
                revision,
                "catalogHash",
                catalog.hash(),
                "tools",
                tools.stream().sorted().toList(),
                "path",
                "/mcp/" + connection + "/" + revision,
                "consumerToken",
                capabilities.issue(scope, connection, revision));
    }

    private HttpServletStatelessServerTransport transport(String path, Gateway.Binding binding) {
        var transport =
                HttpServletStatelessServerTransport.builder()
                        .messageEndpoint(path)
                        .maxRequestSize(maxRequestBytes)
                        .contextExtractor(
                                request ->
                                        McpTransportContext.create(
                                                Map.of(
                                                        "operationId",
                                                        Optional.ofNullable(
                                                                        request.getHeader(
                                                                                "X-Operation-ID"))
                                                                .orElseGet(
                                                                        () ->
                                                                                UUID.randomUUID()
                                                                                        .toString()))))
                        .build();
        var builder =
                McpServer.sync(transport)
                        .serverInfo("agent-studio-authorized-tools", "0.1.0")
                        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build());
        for (var tool : binding.catalog().tools())
            if (binding.approvedTools().contains(tool.name())) {
                builder.toolCall(
                        tool,
                        (context, request) ->
                                gateway.call(
                                        binding.scope(),
                                        binding,
                                        (String) context.get("operationId"),
                                        request.name(),
                                        request.arguments()));
            }
        builder.build();
        return transport;
    }

    private Gateway.Binding load(Gateway.Scope scope, String id, String revision) throws Exception {
        Path file = bindingPath(scope, id, revision);
        Gateway.Binding binding;
        if (gateway.ledger() != null) {
            var row = gateway.ledger().read(false, "runtime", bindingKey(scope, id, revision));
            if (row == null) throw new McpFailure("BINDING_NOT_FOUND");
            binding = JSON.treeToValue(row, Gateway.Binding.class);
        } else {
            if (!Files.isRegularFile(file)) throw new McpFailure("BINDING_NOT_FOUND");
            binding = JSON.readValue(Files.readAllBytes(file), Gateway.Binding.class);
        }
        if (!id.equals(binding.connectionId()) || !revision.equals(binding.revision()))
            throw new McpFailure("FORBIDDEN_SCOPE");
        if (!scope.equals(binding.scope())) throw new McpFailure("FORBIDDEN_SCOPE");
        return binding;
    }

    private String bindingKey(Gateway.Scope scope, String id, String revision) {
        return Gateway.hash(List.of(scope, id, revision));
    }

    private Path bindingPath(Gateway.Scope scope, String id, String revision) {
        return storage.resolve("binding-" + Gateway.hash(List.of(scope, id, revision)) + ".json");
    }

    private Principal authenticate(String header) {
        if (header == null || !header.startsWith("Bearer ")) return null;
        for (var principal : principals)
            if (MessageDigest.isEqual(
                    principal.token().getBytes(StandardCharsets.UTF_8),
                    header.substring(7).getBytes(StandardCharsets.UTF_8))) return principal;
        return capabilities == null ? null : capabilities.verify(header);
    }

    private static void requireRole(Principal principal, String role) {
        if (!principal.role().equals(role)) throw new McpFailure("FORBIDDEN_ROLE");
    }

    private static String credential(JsonNode input) {
        return input.hasNonNull("credentialRef") ? input.path("credentialRef").asText() : null;
    }

    private JsonNode body(HttpServletRequest request) throws Exception {
        if (request.getContentType() == null
                || !request.getContentType().startsWith("application/json"))
            throw new McpFailure("JSON_REQUIRED");
        byte[] bytes = request.getInputStream().readNBytes(maxRequestBytes + 1);
        if (bytes.length > maxRequestBytes) throw new McpFailure("BODY_TOO_LARGE");
        try {
            return JSON.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(bytes);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new McpFailure("INVALID_JSON");
        }
    }

    private static void reply(HttpServletResponse response, int status, Object value)
            throws java.io.IOException {
        if (response.isCommitted()) return;
        response.setStatus(status);
        response.setContentType("application/json;charset=utf-8");
        response.getOutputStream().write(JSON.writeValueAsBytes(value));
    }

    @Override
    public void close() throws Exception {
        try {
            for (var transport : transports.values()) {
                try {
                    transport.closeGracefully().block(java.time.Duration.ofSeconds(5));
                } catch (RuntimeException ignored) {
                }
            }
        } finally {
            try {
                tomcat.stop();
                tomcat.destroy();
            } finally {
                if (gateway.ledger() != null) gateway.ledger().close();
            }
        }
    }
}
