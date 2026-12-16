package io.agentstudio.platform.resources;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.net.URI;
import java.net.http.*;
import java.util.*;

/** Management identity stays in platform; snapshots receive only a binding-scoped capability. */
public final class PlatformMcpBindings {
    private final Resources resources;
    private final PlatformMcpManagement transport;

    PlatformMcpBindings(URI base, String token) {
        this(base, token, null);
    }

    public PlatformMcpBindings(URI base, String token, Resources resources) {
        this(new PlatformMcpManagement(base, token), resources);
    }

    public PlatformMcpBindings(PlatformMcpManagement transport, Resources resources) {
        this.transport = transport;
        this.resources = resources;
    }

    public JsonNode resolve(WorkspacePrincipal principal, String agentId, JsonNode resource)
            throws Exception {
        var manifest = resource.path("manifest");
        var request = ConfigurationStore.JSON.createObjectNode();
        request.set(
                "scope",
                ConfigurationStore.JSON.valueToTree(
                        Map.of(
                                "tenantId",
                                principal.tenantId(),
                                "workspaceId",
                                principal.workspaceId(),
                                "applicationId",
                                agentId)));
        request.put("connectionId", resource.path("id").asText())
                .put("revision", resource.path("revision").asText())
                .put("endpoint", manifest.path("url").asText());
        request.set("approvedReadOnlyTools", manifest.path("allowedTools"));
        if (manifest.has("sourceConfiguration")) {
            if (resources == null)
                throw new ConfigurationStore.Failure(503, "MCP_SOURCE_BINDING_UNAVAILABLE");
            var actor =
                    resources.db.read(
                            c -> {
                                var row =
                                        Jdbc.one(
                                                c,
                                                Accounts.CONTEXT
                                                        + " AND u.id=? AND s.id=? AND t.id=?",
                                                principal.userId(),
                                                principal.workspaceId(),
                                                principal.tenantId());
                                if (row == null) throw Jdbc.fail(403, "WORKSPACE_FORBIDDEN");
                                return Accounts.actor(row, "");
                            });
            // Re-read the exact owner-private immutable resource, never trust a caller-supplied
            // secret reference.
            var fixed =
                    resources.db.read(
                            c ->
                                    resources.get(
                                            c,
                                            actor,
                                            "agent-resource",
                                            resource.path("id").asText(),
                                            resource.path("revision").asLong(),
                                            false));
            if (!fixed.path("manifest").equals(manifest))
                throw Jdbc.fail(409, "MCP_RESOURCE_SNAPSHOT_MISMATCH");
            String catalogHash = manifest.path("sourceCatalogHash").asText();
            if (!catalogHash.matches("[a-f0-9]{64}")) throw Jdbc.fail(400, "MCP_CATALOG_REQUIRED");
            var workspace = new PlatformMcpWorkspaceGateway(resources, transport);
            var source = PlatformMcpWorkspaceGateway.source(manifest.path("sourceConfiguration"));
            request.set("source", source);
            request.set("credentials", workspace.secrets(actor, source));
            request.put("catalogHash", catalogHash);
            request.remove("endpoint");
        }
        var result = transport.internal("/internal/v1/bindings", request);
        if (manifest.has("sourceConfiguration")
                && !manifest.path("sourceCatalogHash").equals(result.path("catalogHash")))
            throw Jdbc.fail(502, "MCP_GATEWAY_INVALID_RESPONSE");
        String expected =
                "/mcp/" + resource.path("id").asText() + "/" + resource.path("revision").asText();
        if (!result.path("path").asText().equals(expected)
                || result.path("consumerToken").asText().isBlank())
            throw new ConfigurationStore.Failure(502, "MCP_GATEWAY_INVALID_RESPONSE");
        var requested = new HashSet<String>();
        manifest.path("allowedTools").forEach(t -> requested.add(t.asText()));
        var actual = new HashSet<String>();
        result.path("tools").forEach(t -> actual.add(t.asText()));
        if (!requested.equals(actual))
            throw new ConfigurationStore.Failure(502, "MCP_GATEWAY_TOOL_MISMATCH");
        var binding =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("url", transport.bindingUrl(expected).toString());
        binding.set("tools", result.path("tools"));
        binding.putObject("headers")
                .put("Authorization", "Bearer " + result.path("consumerToken").asText());
        return binding;
    }
}
