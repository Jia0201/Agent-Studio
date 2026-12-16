package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.net.URI;
import java.util.*;

/**
 * Saved workspace/version snapshots are converted internally; browsers cannot submit network
 * targets.
 */
public final class PlatformMcpWorkspaceGateway {
    final Resources resources;
    final PlatformMcpManagement transport;
    final McpWorkspaceCredentialApi credentials;

    public PlatformMcpWorkspaceGateway(Resources resources, URI gateway, String token) {
        this(resources, new PlatformMcpManagement(gateway, token));
    }

    public PlatformMcpWorkspaceGateway(Resources resources, PlatformMcpManagement transport) {
        this.resources = resources;
        this.transport = transport;
        credentials = new McpWorkspaceCredentialApi(resources);
    }

    static ObjectNode source(JsonNode configuration) {
        String type = configuration.path("sourceType").asText();
        var out = ConfigurationStore.JSON.createObjectNode().put("sourceType", type);
        if (type.equals("remote_mcp")) {
            if (!configuration.at("/connection/transport").asText().equals("streamable-http")
                    || configuration.at("/connection/url").asText().isBlank())
                throw fail(400, "MCP_CONNECTION_REQUIRED");
            out.put("url", configuration.at("/connection/url").asText());
        } else if (!type.equals("http")) throw fail(400, "INVALID_MCP_SOURCE");
        out.set("tools", configuration.path("tools"));
        if (configuration.has("authentication"))
            out.set("authentication", configuration.path("authentication"));
        return out;
    }

    ObjectNode secrets(Accounts.Actor actor, JsonNode source) throws Exception {
        var out = ConfigurationStore.JSON.createObjectNode();
        collect(actor, source.path("authentication"), out);
        for (var tool : source.path("tools")) collect(actor, tool.path("authentication"), out);
        return out;
    }

    private void collect(Accounts.Actor actor, JsonNode auth, ObjectNode out) throws Exception {
        if (auth.isMissingNode() || auth.isNull() || auth.path("type").asText().equals("none"))
            return;
        if (!Set.of("bearer", "header").contains(auth.path("type").asText()))
            throw fail(400, "INVALID_MCP_AUTHENTICATION");
        var ref = auth.path("credentialRef");
        String key = ref.path("id").asText() + "@" + ref.path("revision").asText();
        if (!out.has(key)) out.put(key, credentials.resolve(actor, ref));
    }

    static List<String> enabled(JsonNode configuration) {
        var names = new ArrayList<String>();
        for (var tool : configuration.path("tools"))
            if (tool.path("enabled").asBoolean()) names.add(tool.path("name").asText());
        return List.copyOf(names);
    }

    ObjectNode request(Accounts.Actor actor, JsonNode fixed) throws Exception {
        var configuration = fixed.path("configuration");
        var source = source(configuration);
        var request = ConfigurationStore.JSON.createObjectNode();
        request.set("scope", transport.scope(actor, fixed));
        request.set("source", source);
        request.set("credentials", secrets(actor, source));
        request.set("approvedReadOnlyTools", node(enabled(configuration)));
        return request;
    }

    JsonNode discover(Accounts.Actor actor, JsonNode fixed) throws Exception {
        return transport.internal("/internal/v1/management/discover", request(actor, fixed));
    }

    JsonNode registered(Accounts.Actor actor, JsonNode fixed, String catalogHash) throws Exception {
        var input = request(actor, fixed);
        input.put("catalogHash", catalogHash);
        var result = transport.internal("/internal/v1/management/test-bindings", input);
        String id = result.path("bindingId").asText();
        var wanted = new TreeSet<>(enabled(fixed.path("configuration")));
        var actual = new TreeSet<String>();
        result.path("tools").forEach(t -> actual.add(t.asText()));
        if (!id.matches("[a-f0-9]{64}")
                || !result.path("path").asText().equals("/v1/management-tests/" + id + "/calls")
                || !result.path("consumerToken").asText().startsWith("mcptest1.")
                || !result.path("scope").equals(input.path("scope"))
                || !catalogHash.equals(result.path("catalogHash").asText())
                || !actual.equals(wanted)) throw fail(502, "MCP_GATEWAY_INVALID_RESPONSE");
        return result;
    }

    JsonNode prepare(Accounts.Actor actor, JsonNode fixed, String catalogHash) throws Exception {
        var binding = registered(actor, fixed, catalogHash);
        var out =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("catalogHash", catalogHash)
                        .put("policyApproved", true);
        out.set("tools", binding.path("tools"));
        return out;
    }

    JsonNode call(
            Accounts.Actor actor,
            JsonNode fixed,
            String catalogHash,
            String operationId,
            String tool,
            JsonNode arguments)
            throws Exception {
        var binding = registered(actor, fixed, catalogHash);
        var input =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("operationId", operationId)
                        .put("tool", tool);
        input.set("arguments", arguments);
        return transport.request(
                binding.path("path").asText(), binding.path("consumerToken").asText(), input, true);
    }

    JsonNode audit(
            Accounts.Actor actor, JsonNode fixed, String operationId, String cursor, int limit)
            throws Exception {
        return transport.audit(actor, fixed, operationId, cursor, limit);
    }
}
