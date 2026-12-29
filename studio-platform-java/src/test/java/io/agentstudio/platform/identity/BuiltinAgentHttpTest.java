package io.agentstudio.platform.identity;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.resources.Resources;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class BuiltinAgentHttpTest {
    @FunctionalInterface
    private interface SessionCheck {
        void run(AccountsApiTest client, String session) throws Exception;
    }

    private static void withStoredSession(SessionCheck check) throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(source, PlatformSchema.CURRENT);
        db.read(c -> {
            ProjectionFixture.install(c);
            return null;
        });
        var accounts = new Accounts(db, true);
        String phone = "19900000315", password = "Example-" + UUID.randomUUID();
        var admin = accounts.bootstrap(phone, password, "测试用户");
        var owner = new WorkspacePrincipal(admin.get("tenantId"), admin.get("workspaceId"), admin.get("userId"));
        var store = new ConfigurationStore(source, db.schema);
        var resources = new Resources(db, new byte[32], Set.of());
        var history = new BuilderStore(db);
        var session = UUID.randomUUID().toString();
        var lease = history.begin(owner, session, 0, "operation", ConfigurationStore.hash("operation"), "start");
        var saved = ConfigurationStore.JSON.createObjectNode().put("id", session).put("mode", "smart").put("revision", 1);
        saved.putObject("draft").put("name", "测试助手");
        var turns = saved.putArray("turns");
        var steps = turns.addObject().put("runId", "11111111-1111-4111-8111-111111111111")
                .put("input", "synthetic").put("reply", "private").putArray("agentSteps");
        steps.addObject().put("step", "agent").put("seq", "2").put("kind", "model_start")
                .put("at", Instant.now().toString()).put("iteration", 1).put("payload", "private");
        steps.addObject().put("step", "agent").put("seq", "3").put("kind", "model_end")
                .put("at", Instant.now().toString()).put("iteration", 1).put("failed", true);
        turns.addObject().put("runId", session).put("state", "answered").put("input", "synthetic").put("reply", "private")
                .putArray("records").addObject().put("step", "accepted").put("at", Instant.now().toString());
        history.complete(owner, lease, saved, false);
        var routes = new WorkbenchFixture(accounts, resources, Set.of("http://127.0.0.1:5180"), false);
        routes.builder = new AgentBuilderApi(new AgentApplicationsApi(store, resources, null), null);
        try (routes; var server = new PlatformServer(0, store, Map.of(), null, routes.build())) {
            var client = new AccountsApiTest();
            client.server = server;
            server.start();
            client.resetClient();
            client.login(phone, password);
            check.run(client, session);
        }
    }

    @Test
    void sessionQueriesAcceptOnlyTheDocumentedParameters() throws Exception {
        var cases = ConfigurationStore.JSON.readTree(
                Path.of("../studio-contracts/fixtures/agent-builder-queries.json").toFile());
        withStoredSession((client, session) -> {
            String root = "/agent-builder/sessions";
            var routes = Map.of("sessionIndexQuery", root, "historyQuery", root + "/history",
                    "debugQuery", root + "/" + session + "/debug",
                    "debugStepsQuery", root + "/" + session + "/debug/steps");
            var checks = new ArrayList<Executable>();
            for (var route : routes.entrySet()) {
                var examples = cases.required(route.getKey());
                for (var sample : examples.required("valid"))
                    checkSessionPage(client, session, route, sample.asText());
                for (var group : examples.required("invalid").properties())
                    for (var sample : group.getValue())
                        checks.add(() -> checkRejected(client, session, route.getValue() + sample.asText(), group.getKey()));
            }
            assertAll(checks);
        });
    }

    private static void checkSessionPage(AccountsApiTest client, String session,
            Map.Entry<String, String> route, String query) throws Exception {
        var response = client.call("GET", route.getValue() + query, null);
        assertEquals(200, response.statusCode(), route.getKey());
        var body = client.json(response);
        if (route.getKey().equals("sessionIndexQuery")) {
            if (query.contains("includeHistory=false")) assertTrue(body.required("items").isEmpty());
            else assertEquals(session, body.at("/items/0/id").asText());
        } else if (route.getKey().equals("historyQuery")) assertEquals(1, body.path("total").asInt());
        else {
            assertEquals(session, body.path("id").asText());
            if (route.getKey().equals("debugStepsQuery")) {
                assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
                assertEquals(4, body.size());
                assertEquals(query.substring("?runId=".length()), body.get("runId").asText());
                assertTrue(body.get("traceId").asText().matches("[0-9a-f]{32}"));
                assertEquals(2, body.get("agentSteps").size());
                assertEquals("2", body.at("/agentSteps/0/seq").textValue());
                assertTrue(body.at("/agentSteps/0/iteration").isIntegralNumber());
                assertTrue(body.at("/agentSteps/1/failed").booleanValue());
                assertFalse(response.body().contains("private"));
                assertFalse(response.body().contains("synthetic"));
                var path = route.getValue() + "?runId=";
                assertTrue(client.json(client.call("GET", path + session, null)).required("agentSteps").isEmpty());
                assertEquals(404, client.call("GET", path + UUID.randomUUID(), null).statusCode());
                assertEquals(405, client.call("POST", path + session, Map.of()).statusCode());
            }
        }
    }

    private static void checkRejected(AccountsApiTest client, String session, String path, String code) throws Exception {
        var response = client.call("GET", path, null);
        assertEquals(400, response.statusCode());
        assertEquals(code, client.json(response).path("code").asText());
        assertFalse(response.body().contains(session));
    }

    @Test
    void administratorReadsMountedSkillsAndOneOwnedOperation() throws Exception {
        withStoredSession((client, session) -> {
            var response = client.call("GET", "/agent-builder/builtin", null);
            assertEquals(200, response.statusCode());
            var catalog = client.json(response);
            var counts = Map.of("agent-builder", 2, "skill-builder", 2, "a2ui-builder", 5);
            int checked = 0;
            for (JsonNode agent : catalog.path("agents")) {
                String id = agent.path("id").asText();
                if (!counts.containsKey(id)) continue;
                checked++;
                assertEquals(counts.get(id).intValue(), agent.path("skills").size());
                assertFalse(agent.path("tools").toString().contains("会话权限"));
                if (id.equals("skill-builder")) {
                    assertEquals("skill-creator", agent.at("/skills/0/id").asText());
                    assertEquals("verification-before-completion", agent.at("/skills/1/id").asText());
                }
            }
            assertEquals(counts.size(), checked);
            var record = catalog.at("/activity/0");
            assertEquals(session, record.path("sessionId").asText());
            String path = "/agent-builder/builtin/activity/" + session + "?action=start&createdAt="
                    + URLEncoder.encode(record.path("createdAt").asText(), StandardCharsets.UTF_8);
            var detail = client.call("GET", path, null);
            assertEquals(200, detail.statusCode());
            assertTrue(detail.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
            assertEquals("answered", client.json(detail).path("result").asText());
            assertEquals("accepted", client.json(detail).at("/steps/0/step").asText());
            assertFalse(detail.body().contains("synthetic"));
            assertEquals(404, client.call("GET", path.replace(session, UUID.randomUUID().toString()), null).statusCode());
            assertEquals(405, client.call("POST", path, Map.of()).statusCode());
        });
    }
}
