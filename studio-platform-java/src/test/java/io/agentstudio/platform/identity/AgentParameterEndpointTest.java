package io.agentstudio.platform.identity;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class AgentParameterEndpointTest {
    @Test
    void draftErrorIdentifiesTheMemberAndParameterWithoutEchoingTheValue() throws Exception {
        var fixture = new AgentApplicationsApiTest();
        fixture.setup();
        var accounts = new Accounts(fixture.db, true);
        var routes = new WorkbenchFixture(accounts, fixture.resources,
                Set.of("http://127.0.0.1:5180"), false);
        routes.agentApplications = new AgentApplicationsApi(fixture.store, fixture.resources, null);
        try (routes; var server = new PlatformServer(0, fixture.store, Map.of(), null, routes.build())) {
            var client = new AccountsApiTest();
            client.server = server;
            server.start();
            client.resetClient();
            client.login("19900000301", "Controlled-password-only");
            var connection = client.ok(client.call("POST", "/provider-catalog/openai/import",
                    Map.of("modelIds", List.of("gpt-5.6-sol"), "apiKey", UUID.randomUUID().toString(),
                            "idempotencyKey", UUID.randomUUID().toString())));
            var deployment = connection.at("/deploymentIds/0").asText();
            var settings = client.ok(client.call("GET", "/deployments/" + deployment
                    + "/parameter-settings?operation=chat", null));
            assertEquals(deployment, settings.path("deploymentId").asText());
            var agent = client.ok(client.call("POST", "/agent-applications",
                    Map.of("name", "合成助手", "kind", "single", "templateKey", "single",
                            "systemPrompt", "合成测试", "deploymentId", deployment),
                    true, UUID.randomUUID().toString()));
            var definition = agent.at("/draft/definition");
            ((ObjectNode) definition.at("/members/0")).putObject("parameterSettings")
                    .putObject("temperature").put("mode", "custom").put("value", 0.87654);
            var path = "/agent-applications/" + agent.at("/application/id").asText();
            var request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/api" + path + "/draft"))
                    .header("Origin", "http://127.0.0.1:5180")
                    .header("X-Studio-Request", "1")
                    .header("Content-Type", "application/json")
                    .header("If-Match", "1")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(
                            Jdbc.json(Map.of("definition", definition))))
                    .build();
            var response = client.client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(400, response.statusCode());
            var error = client.json(response);
            assertEquals("PARAMETER_UNSUPPORTED", error.path("code").asText());
            assertEquals(0, error.path("memberIndex").asInt(-1));
            assertEquals("温度", error.path("parameterLabel").asText());
            assertEquals("第 1 位成员的「温度」不受当前模型支持。请在高级设置中修改该项或恢复默认。",
                    error.path("message").asText());
            assertFalse(response.body().contains("0.87654"));
            assertEquals(1, client.ok(client.call("GET", path, null)).at("/draft/revision").asInt());
        }
    }
}
