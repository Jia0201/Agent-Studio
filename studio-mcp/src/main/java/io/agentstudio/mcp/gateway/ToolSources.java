package io.agentstudio.mcp.gateway;

import com.fasterxml.jackson.databind.*;

import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.protocol.ToolPayloads;
import io.modelcontextprotocol.spec.McpSchema;

import java.net.URI;
import java.time.Duration;
import java.util.*;

/**
 * Reference-only source descriptions persist; upstream secrets are held only in bounded process
 * memory.
 */
public final class ToolSources {
    public record Source(JsonNode configuration) {}

    private final Gateway gateway;
    private final Set<URI> endpoints;
    private final Duration connectTimeout;
    private final Map<String, String> secrets = new HashMap<>();
    private final Set<String> revoked = new HashSet<>();
    private volatile HttpToolAdapter http;

    ToolSources(Gateway gateway, Set<URI> endpoints) {
        this(gateway, endpoints, Duration.ofSeconds(3));
    }

    ToolSources(Gateway gateway, Set<URI> endpoints, Duration connectTimeout) {
        this.gateway = gateway;
        this.endpoints = endpoints;
        this.connectTimeout = connectTimeout;
        http = new HttpToolAdapter(endpoints, Set.of(), connectTimeout);
    }

    public void revoke(String id) {
        if (!id.matches("[a-fA-F0-9-]{36}")) throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
        synchronized (secrets) {
            secrets.keySet().removeIf(key -> key.startsWith(id + "@"));
            if (revoked.size() >= 10000 && !revoked.contains(id))
                throw new McpFailure("CREDENTIAL_CAPACITY");
            revoked.add(id);
        }
    }

    public void approvals(Set<String> digests) {
        http = new HttpToolAdapter(endpoints, digests, connectTimeout);
    }

    int approvedHttpToolCount() {
        return http.approvalCount();
    }

    static String credentialKey(JsonNode authentication) {
        var ref = authentication.path("credentialRef");
        if (!ref.path("id").asText().matches("[a-fA-F0-9-]{36}")
                || !ref.path("revision").isTextual()
                || !ref.path("revision").asText().matches("[1-9][0-9]{0,18}"))
            throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
        return ref.path("id").asText() + "@" + ref.path("revision").asText();
    }

    private static void auth(JsonNode authentication) {
        if (authentication.isMissingNode() || authentication.isNull()) return;
        ToolPayloads.fields(authentication, "type", "headerName", "credentialRef");
        String type = authentication.path("type").asText();
        if (type.equals("none")) {
            if (authentication.has("headerName") || authentication.has("credentialRef"))
                throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
            return;
        }
        if (!Set.of("bearer", "header").contains(type))
            throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
        credentialKey(authentication);
        ToolPayloads.fields(authentication.path("credentialRef"), "id", "revision");
        if (type.equals("header"))
            HttpToolAdapter.header(authentication.path("headerName").asText());
        else if (authentication.has("headerName"))
            throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
    }

    public Source register(JsonNode config, JsonNode credentials) {
        ToolPayloads.fields(config, "sourceType", "url", "authentication", "tools");
        String type = config.path("sourceType").asText();
        if (!Set.of("remote_mcp", "http").contains(type))
            throw new McpFailure("INVALID_MCP_SOURCE");
        auth(config.path("authentication"));
        if (!config.path("tools").isArray() || config.path("tools").size() > 32)
            throw new McpFailure("INVALID_MCP_SOURCE");
        var refs = new HashSet<String>();
        collect(config.path("authentication"), refs);
        var names = new HashSet<String>();
        for (var tool : config.path("tools")) {
            if (!names.add(tool.path("name").asText())) throw new McpFailure("DUPLICATE_TOOL");
            if (type.equals("http")) {
                HttpToolAdapter.validate(tool);
                auth(tool.path("authentication"));
                collect(tool.path("authentication"), refs);
            } else {
                ToolPayloads.fields(tool, "name", "enabled");
                if (!ToolPayloads.validToolName(tool.path("name").asText())
                        || !tool.path("enabled").isBoolean())
                    throw new McpFailure("INVALID_MCP_SOURCE");
            }
        }
        if (type.equals("remote_mcp")) {
            URI endpoint;
            try {
                endpoint = URI.create(config.path("url").asText());
            } catch (Exception e) {
                throw new McpFailure("INVALID_MCP_SOURCE");
            }
            HttpToolAdapter.safe(endpoint);
            if (!endpoints.contains(endpoint)) throw new McpFailure("ENDPOINT_NOT_ALLOWED");
        } else if (config.has("url")) throw new McpFailure("INVALID_MCP_SOURCE");
        if (credentials != null && !credentials.isMissingNode() && !credentials.isNull()) {
            if (!credentials.isObject()) throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
            credentials
                    .fieldNames()
                    .forEachRemaining(
                            k -> {
                                if (!refs.contains(k))
                                    throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
                            });
        }
        synchronized (secrets) {
            for (String ref : refs) {
                if (revoked.contains(ref.substring(0, ref.indexOf('@'))))
                    throw new McpFailure("CREDENTIAL_REVOKED");
                JsonNode supplied = credentials == null ? null : credentials.get(ref);
                if (supplied != null) {
                    if (!supplied.isTextual()
                            || supplied.asText().isBlank()
                            || supplied.asText().length() > 8192
                            || supplied.asText().contains("\r")
                            || supplied.asText().contains("\n"))
                        throw new McpFailure("INVALID_CREDENTIAL_REFERENCE");
                    String previous = secrets.get(ref);
                    if (previous != null && !previous.equals(supplied.asText()))
                        throw new McpFailure("CREDENTIAL_BINDING_CONFLICT");
                    if (previous == null && secrets.size() >= 1024)
                        throw new McpFailure("CREDENTIAL_CAPACITY");
                    secrets.put(ref, supplied.asText());
                }
                if (!secrets.containsKey(ref)) throw new McpFailure("CREDENTIAL_UNAVAILABLE");
            }
        }
        return new Source(config.deepCopy());
    }

    private static void collect(JsonNode auth, Set<String> refs) {
        if (auth.hasNonNull("type") && !auth.path("type").asText().equals("none"))
            refs.add(credentialKey(auth));
    }

    private HttpToolAdapter.SecretHeader secret(JsonNode auth) {
        if (auth.isMissingNode() || auth.isNull() || auth.path("type").asText().equals("none"))
            return null;
        String raw;
        synchronized (secrets) {
            String key = credentialKey(auth);
            if (revoked.contains(key.substring(0, key.indexOf('@'))))
                throw new McpFailure("CREDENTIAL_REVOKED");
            raw = secrets.get(key);
        }
        if (raw == null) throw new McpFailure("CREDENTIAL_UNAVAILABLE");
        return new HttpToolAdapter.SecretHeader(
                auth.path("type").asText().equals("bearer")
                        ? "Authorization"
                        : auth.path("headerName").asText(),
                auth.path("type").asText().equals("bearer") ? "Bearer " + raw : raw);
    }

    public boolean isHttp(Source source) {
        return source.configuration().path("sourceType").asText().equals("http");
    }

    public URI endpoint(Source source) {
        var config = source.configuration();
        if (!isHttp(source)) return URI.create(config.path("url").asText());
        if (config.path("tools").isEmpty()) throw new McpFailure("TOOL_NOT_IN_CATALOG");
        return URI.create(
                config.at("/tools/0/request/url")
                        .asText()
                        .replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*}", "placeholder"));
    }

    public Gateway.Catalog discover(Source source) {
        if (!isHttp(source)) {
            var header = secret(source.configuration().path("authentication"));
            var client = gateway.connectSource(endpoint(source), header);
            try {
                return gateway.catalog(client, header);
            } finally {
                client.close();
            }
        }
        var tools = new ArrayList<McpSchema.Tool>();
        for (var tool : source.configuration().path("tools"))
            if (tool.path("enabled").asBoolean()) tools.add(http.describe(tool));
        tools.sort(Comparator.comparing(McpSchema.Tool::name));
        return new Gateway.Catalog(List.copyOf(tools), Gateway.hash(tools));
    }

    public void approved(Source source, Set<String> tools, Map<URI, Set<String>> remotePolicy) {
        secret(source.configuration().path("authentication"));
        if (!isHttp(source)) {
            if (!remotePolicy.getOrDefault(endpoint(source), Set.of()).containsAll(tools))
                throw new McpFailure("MCP_GATEWAY_APPROVAL_REQUIRED");
            return;
        }
        for (String name : tools) {
            var tool = tool(source, name);
            if (tool.has("authentication")) secret(tool.path("authentication"));
            http.authorize(effective(source, tool));
        }
    }

    static JsonNode effective(Source source, JsonNode tool) {
        var result = tool.deepCopy();
        if (!result.has("authentication") && source.configuration().has("authentication"))
            ((com.fasterxml.jackson.databind.node.ObjectNode) result)
                    .set(
                            "authentication",
                            source.configuration().path("authentication").deepCopy());
        return result;
    }

    JsonNode tool(Source source, String name) {
        for (var tool : source.configuration().path("tools"))
            if (tool.path("name").asText().equals(name) && tool.path("enabled").asBoolean())
                return tool;
        throw new McpFailure("TOOL_NOT_AUTHORIZED");
    }

    /** Verified remote MCP connection reused across drift check and callTool to avoid double RPCs. */
    final class VerifiedRemoteSession implements AutoCloseable {
        private final io.modelcontextprotocol.client.McpSyncClient client;
        private final HttpToolAdapter.SecretHeader header;

        VerifiedRemoteSession(
                io.modelcontextprotocol.client.McpSyncClient client,
                HttpToolAdapter.SecretHeader header) {
            this.client = client;
            this.header = header;
        }

        McpSchema.CallToolResult callTool(String name, Map<String, Object> arguments) {
            var result =
                    client.callTool(
                            McpSchema.CallToolRequest.builder(name).arguments(arguments).build());
            if (header == null) return result;
            try {
                return ToolSourcesJson.JSON.treeToValue(
                        HttpToolAdapter.scrub(ToolSourcesJson.JSON.valueToTree(result), header),
                        McpSchema.CallToolResult.class);
            } catch (Exception e) {
                throw new McpFailure("INVALID_TOOL_RESULT");
            }
        }

        @Override
        public void close() {
            client.close();
        }
    }

    VerifiedRemoteSession openVerifiedRemote(Source source, String catalogHash) {
        var header = secret(source.configuration().path("authentication"));
        var client = gateway.connectSource(endpoint(source), header);
        try {
            if (!gateway.catalog(client, header).hash().equals(catalogHash)) {
                client.close();
                throw new McpFailure("CATALOG_DRIFT");
            }
            return new VerifiedRemoteSession(client, header);
        } catch (RuntimeException failure) {
            client.close();
            throw failure;
        }
    }

    McpSchema.CallToolResult callHttpPrevalidated(
            Source source, String name, Map<String, Object> arguments) {
        var tool = tool(source, name);
        var auth =
                tool.has("authentication")
                        ? tool.path("authentication")
                        : source.configuration().path("authentication");
        try {
            return http.callPrevalidated(effective(source, tool), arguments, secret(auth));
        } catch (McpFailure error) {
            if (error.code.equals("TOOL_RESULT_UNKNOWN")
                    || error.code.equals("CREDENTIAL_UNAVAILABLE")) throw error;
            return HttpToolAdapter.error(
                    error.code, 0, com.fasterxml.jackson.databind.node.NullNode.instance);
        }
    }

    McpSchema.CallToolResult call(
            Source source, String catalogHash, String name, Map<String, Object> arguments) {
        if (isHttp(source)) {
            return callHttpPrevalidated(source, name, arguments);
        }
        try (var session = openVerifiedRemote(source, catalogHash)) {
            return session.callTool(name, arguments);
        }
    }

    private static final class ToolSourcesJson {
        static final ObjectMapper JSON = new ObjectMapper();
    }
}
