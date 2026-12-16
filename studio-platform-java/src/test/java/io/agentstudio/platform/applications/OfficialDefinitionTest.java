package io.agentstudio.platform.applications;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;

import java.net.*;
import java.util.*;

/** Transport contract against routes verified in the pinned official source, not Live proof. */
class OfficialDefinitionTest {
    @Test
    void skillsPublishThroughOfficialWorkspaceBeforeAgentCreate() throws Exception {
        var requests = new ArrayList<Map.Entry<String, JsonNode>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    var path = exchange.getRequestURI().getPath();
                    var body = ConfigurationStore.JSON.readTree(exchange.getRequestBody());
                    requests.add(Map.entry(path, body));
                    Object response =
                            path.equals("/api/workspaces")
                                    ? Map.of("id", "ws_fixture")
                                    : path.endsWith("/publish")
                                            ? Map.of(
                                                    "version",
                                                    3,
                                                    "digest",
                                                    "fixed-workspace-digest")
                                            : Map.of("ok", true);
                    var bytes = ConfigurationStore.JSON.writeValueAsBytes(response);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
        server.start();
        try {
            var p = new WorkspacePrincipal("tenant", "workspace", "owner");
            var scopes =
                    ConfigurationStore.JSON.valueToTree(
                            List.of(
                                    Map.of(
                                            "tenantId",
                                            "tenant",
                                            "workspaceId",
                                            "workspace",
                                            "userId",
                                            "owner",
                                            "officialTenant",
                                            "default",
                                            "officialNamespace",
                                            "isolated")));
            var client =
                    new OfficialServiceClient(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                            "controlled-token",
                            scopes);
            var definition =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("name", "Agent")
                            .put("system", "Exact instructions");
            definition
                    .putArray("tools")
                    .addObject()
                    .put("type", "agent_toolset")
                    .putObject("defaultConfig")
                    .put("enabled", false);
            definition.putArray("mcpServers");
            definition.putArray("skills").addObject().put("type", "workspace").put("name", "order");
            definition
                    .putObject("definitionFiles")
                    .put(
                            "skills/order/SKILL.md",
                            "---\nname: order\ndescription: Order guide\n---\nUse lookup_order.");
            var body = ConfigurationStore.JSON.createObjectNode();
            body.set("definition", definition);
            client.request(p, "POST", "/api/v1/agents", body);
            assertEquals(
                    List.of(
                            "/api/workspaces",
                            "/api/workspaces/ws_fixture/file",
                            "/api/workspaces/ws_fixture/file",
                            "/api/workspaces/ws_fixture/publish",
                            "/api/v1/agents"),
                    requests.stream().map(Map.Entry::getKey).toList());
            assertFalse(
                    requests.get(0)
                            .getValue()
                            .at("/tools/0/defaultConfig/enabled")
                            .asBoolean(true));
            assertEquals("Exact instructions", requests.get(1).getValue().path("content").asText());
            var finalDefinition = requests.get(4).getValue().path("definition");
            assertEquals("ws_fixture", finalDefinition.path("workspaceId").asText());
            assertEquals(3, finalDefinition.at("/workspaceBinding/version").asInt());
            assertFalse(finalDefinition.has("definitionFiles"));
            client.request(p, "POST", "/api/v1/agents", body);
            assertEquals(6, requests.size());
            var dynamic =
                    new OfficialServiceClient(
                                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                                    "controlled-token")
                            .dynamicScopes("default");
            assertNotEquals(
                    dynamic.scope(p).path("officialNamespace"),
                    dynamic.scope(new WorkspacePrincipal("tenant", "workspace", "other"))
                            .path("officialNamespace"));
        } finally {
            server.stop(0);
        }
    }
}
