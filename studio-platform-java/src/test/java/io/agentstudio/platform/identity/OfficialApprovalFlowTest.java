package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.execution.*;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.persistence.*;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.Resources;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Reuses an approved migrated fixture only. No database provisioning, migration or model vendor. */
class OfficialApprovalFlowTest {
    private static final boolean REJECT = "reject".equals(System.getenv("STUDIO_FLOW_DECISION"));

    @Test
    @EnabledIfEnvironmentVariable(named = "STUDIO_APPROVAL_FIXTURE", matches = "studio_fixture_[0-9a-f]{32}_new")
    void officialService() throws Exception {
        String catalog = System.getenv("STUDIO_APPROVAL_FIXTURE");
        if (!catalog.matches("studio_fixture_[0-9a-f]{32}_new")) throw new IllegalStateException();
        var config = ConfigurationStore.JSON.readTree(
                Files.readString(Path.of(System.getenv("STUDIO_APPROVAL_SERVICE"))));
        URI gateway = local(config, "baseUrl"), runtime = local(config, "runtimeBaseUrl");
        try (var pool = PlatformMigrationTest.pool(catalog);
                var model = new ControlledStrategyModel(18307, REJECT)) {
            try (var connection = pool.getConnection()) {
                assertEquals(catalog, connection.getCatalog());
                assertTrue(connection.getMetaData().getDatabaseProductVersion().startsWith("8.0."));
            }
            var db = new Jdbc(pool, PlatformSchema.check(pool));
            var accounts = new Accounts(db, true);
            String phone = "199" + String.format(Locale.ROOT, "%08d", new java.security.SecureRandom().nextInt(100000000));
            String password = Passwords.token();
            var owner = accounts.bootstrap(phone, password, "合成运行确认验收");
            var resources = new Resources(db, new byte[32], Set.of(model.endpoint()));
            var store = new ConfigurationStore(pool, db.schema)
                    .freezeWith(new ExecutionResources(resources)::freezeDefinition);
            var definition = node(Map.of("environmentId", config.get("environmentId"),
                    "vaultIds", config.path("vaultIds")));
            var compiler = new DefinitionCompiler(definition, resources)
                    .fixedTeams(true).executionStrategies(true).confirmTeamDelegation(true);
            ObjectNode scope = ConfigurationStore.JSON.valueToTree(owner);
            scope.put("officialTenant", config.get("officialTenant").asText())
                    .put("officialNamespace", config.get("officialNamespace").asText());
            var upstream = new OfficialServiceClient(gateway, config.get("token").asText(),
                    ConfigurationStore.JSON.createArrayNode().add(scope))
                    .runtime(runtime, config.get("internalToken").asText());
            var execution = new ExecutionLinks(pool, store, compiler, upstream);
            try (var routes = new WorkbenchFixture(accounts, resources, Set.of("http://127.0.0.1:5180"), false)) {
                if (System.getenv("STUDIO_APPROVAL_WEB") != null) routes.creationDirectories(store);
                routes.agentApplications = new AgentApplicationsApi(store, resources, execution);
                routes.builder = new AgentBuilderApi(routes.agentApplications, null);
                try (var server = new PlatformServer(18300, store, Map.of(), execution, routes.build())) {
                    server.modelCredentials(new InternalModelAccess(resources, config.get("modelResourceToken").asText()));
                    server.start();
                    var client = new AccountsApiTest();
                    client.server = server;
                    client.resetClient();
                    client.login(phone, password);
                    var actor = accounts.authenticate(client.session());
                    var connection = node(resources.customConnection(actor, node(Map.of(
                            "name", "受控模型", "protocol", "openai", "baseUrl", model.endpoint(),
                            "credentialAlias", "fixture", "apiKey", "not-a-live-credential"))));
                    var deployment = resources.deployment(actor, null, node(Map.of(
                            "name", "受控模型", "model", "controlled-model",
                            "providerId", connection.path("providerId").asText(),
                            "credentialId", connection.path("credentialId").asText(),
                            "capabilities", Map.of("operations", List.of("chat"),
                                    "parameters", List.of("temperature")),
                            "parameters", Map.of("temperature", 0))));
                    exercise(client, deployment.path("id").asText(), model, phone, password);
                }
            }
        }
    }

    private static URI local(JsonNode config, String field) {
        var uri = URI.create(config.get(field).asText());
        assertEquals("127.0.0.1", uri.getHost());
        assertTrue(uri.getPort() >= 18301 && uri.getPort() <= 18304);
        return uri;
    }

    private static void exercise(AccountsApiTest client, String modelId, ControlledStrategyModel model, String phone, String password)
            throws Exception {
        var policy = ConfigurationStore.JSON.readTree("""
                {"mode":"plan","collaboration":"teams","leader":"","maxIterations":12,
                 "timeoutSeconds":300,"steps":5,"replans":2,"replan":true,"showProgress":true,
                 "shareProgress":true,"discussion":true,"review":true,"reassign":false,
                 "parallelism":2,"rounds":3,
                 "members":[{"id":"reviewer","name":"审核","role":"复核结论","deploymentId":""}]}
                """);
        model.target("member_reviewer");
        JsonNode webReceipt = null;
        var created = switch (System.getenv().getOrDefault("STUDIO_APPROVAL_ORIGIN","playground")) {
            case "builder" -> createFromHome(client, model, modelId, policy);
            case "home-web" -> {
                model.expectBuilder(policy);
                var web = Path.of(System.getenv("STUDIO_APPROVAL_WEB")).toRealPath();
                var file = web.resolve("output/create-review/builder-" + UUID.randomUUID() + ".txt");
                browser(client.server.port(), phone, password, Map.of(
                        "STUDIO_FLOW_MODE", "builder", "STUDIO_FLOW_BUILDER_SEND", "1",
                        "STUDIO_FLOW_BUILDER_RESULT", file.toString()));
                webReceipt = ConfigurationStore.JSON.readTree(Files.readString(file));
                String id = UUID.fromString(webReceipt.path("applicationId").asText()).toString();
                var detail = client.ok(client.call("GET","/agent-applications/" + id,null));
                assertEquals(1,detail.at("/draft/revision").asInt());
                assertTrue(detail.at("/draft/definition/execution/shareProgress").asBoolean());
                yield detail;
            }
            case "playground" -> client.ok(client.call("POST", "/agent-applications",
                Map.of("name","委派确认验收","kind","multi","templateKey","supervisor",
                        "systemPrompt","请按计划执行","deploymentId",modelId,"execution",policy),
                true, "create"));
            default -> throw new IllegalArgumentException("Invalid test origin");
        };
        String path = "/agent-applications/" + created.at("/application/id").asText();
        String session, seq;
        if (webReceipt != null) {
            session = UUID.fromString(webReceipt.path("sessionId").asText()).toString();
            seq = webReceipt.path("inputEventSeq").asText();
        } else {
            var compiled = client.ok(client.call("POST", path + "/compile", Map.of("expectedRevision", 1)));
            var request = Map.of("applicationVersionId", compiled.path("versionId").asText(), "input","受控审批演练");
            var sent = client.ok(client.call("POST", "/agent-runs", request, true, "submit"));
            session = sent.path("sessionId").asText();
            seq = sent.at("/receipt/inputEventSeq").asText();
        }
        assertTrue(seq.matches("[1-9][0-9]*"), "Missing official input receipt");
        String query = "?sessionId=" + session;
        var waiting = await(client, path + "/runs" + query, seq, "waiting_tool_confirmation", model);
        assertEquals(2, model.calls(), "No child before approval");
        var ticket = waiting.at("/toolConfirmations/0");
        assertEquals("agent_spawn", ticket.path("toolName").asText());
        assertTrue(ticket.path("canDecide").asBoolean());
        assertEquals("审核", ticket.path("targetMemberName").asText());
        assertEquals(1, waiting.path("toolConfirmations").size());
        String run = "/agent-runs/" + waiting.path("id").asText();
        String decide = run + "/tool-confirmations/" + ticket.path("id").asText() + query;
        var payload = Map.of("decision", REJECT ? "reject" : "approve");
        assertEquals(400, client.call("POST", decide, Map.of("decision", "always_allow")).statusCode());
        if (System.getenv("STUDIO_APPROVAL_WEB") != null) {
            browser(client.server.port(), phone, password, Map.of(
                    "STUDIO_FLOW_MODE", "approval", "STUDIO_FLOW_APP", created.at("/application/id").asText(),
                    "STUDIO_FLOW_RUN_SESSION", session, "STUDIO_FLOW_RUN", waiting.path("id").asText()));
        }
        var receipt = client.ok(client.call("POST", decide, payload));
        assertTrue(receipt.path("accepted").asBoolean());
        assertEquals(receipt, client.ok(client.call("POST", decide, payload)));
        assertEquals(409, client.call("POST", decide, Map.of("decision", REJECT ? "approve" : "reject")).statusCode());
        var done = await(client, path + "/runs" + query, seq, "succeeded", model);
        assertEquals(waiting.path("id"), done.path("id"));
        assertFalse(done.has("toolConfirmations"));
        assertEquals(REJECT ? "delegation declined" : "leader summary", done.at("/result/text").asText());
        var events = client.ok(client.call("GET",run + "/events" + query, null));
        int confirmations = 0;
        var progress = new ArrayList<Integer>();
        for (var event : events.path("items")) {
            if ("user.tool_confirmation".equals(event.path("eventType").asText())) {
                confirmations++;
                assertTrue(event.at("/payload/allow").isBoolean());
                assertEquals(!REJECT, event.at("/payload/allow").asBoolean());
            }
            if (event.at("/payload/studioProgress/completed").isNumber())
                progress.add(event.at("/payload/studioProgress/completed").intValue());
        }
        assertEquals(1, confirmations);
        assertEquals(List.of(0,1), progress);
        model.verify();
        System.out.println("OFFICIAL_APPROVAL_OK sameRun=true rejected=" + REJECT + " calls=" + model.calls() + " decisions=1 progress=0,1"
                + " events=" + events.path("items").size());
    }

    private static JsonNode createFromHome(AccountsApiTest client, ControlledStrategyModel model,
            String modelId, JsonNode policy) throws Exception {
        String path = "/agent-builder/sessions/" + UUID.randomUUID();
        model.expectBuilder(policy);
        var initial = Map.of("action","start","mode","step","revision",0,
                "builderDeploymentId",modelId,"input","创建计划团队");
        var proposal = client.ok(client.call("POST",path,initial,true,"home-propose"));
        assertEquals("pending",proposal.at("/turns/0/state").asText());
        assertTrue(proposal.at("/turns/0/runId").isTextual());
        assertFalse(proposal.has("application"));
        assertEquals(proposal,client.ok(client.call("POST",path,initial,true,"home-propose")));
        var approved = client.ok(client.call("POST",path,Map.of("action","approve","revision",1),true,"home-approve"));
        assertEquals("teams",approved.at("/draft/execution/collaboration").asText());
        assertTrue(approved.at("/draft/execution/shareProgress").asBoolean());
        assertFalse(approved.has("application"));
        var saved = client.ok(client.call("POST",path,Map.of("action","save","revision",2),true,"home-save"));
        assertEquals(saved,client.ok(client.call("GET",path,null)));
        assertEquals(1,saved.at("/application/draft/revision").asInt());
        assertEquals(0,model.calls(), "Editing a draft must not run its team");
        System.out.println("APPROVAL_CHECK builder decided and saved");
        return saved.path("application");
    }

    private static void browser(int port, String phone, String password, Map<String,String> scenario)
            throws Exception {
        var web = Path.of(System.getenv("STUDIO_APPROVAL_WEB")).toRealPath();
        var launch = new ProcessBuilder("node", "tests/browser/mysql-creation-flow.mjs")
                .directory(web.toFile()).inheritIO();
        var env = launch.environment();
        env.keySet().retainAll(Set.of("PATH", "HOME", "TMPDIR", "LANG", "PLAYWRIGHT_BROWSERS_PATH",
                "STUDIO_BROWSER_EXECUTABLE", "STUDIO_FLOW_DIST", "STUDIO_FLOW_DECISION"));
        env.putAll(Map.of("STUDIO_FLOW_API", "http://127.0.0.1:" + port,
                "STUDIO_FLOW_PHONE", phone, "STUDIO_FLOW_PASSWORD", password));
        env.putAll(scenario);
        var child = launch.start();
        try {
            assertTrue(child.waitFor(200, TimeUnit.SECONDS), "Confirmation page timed out");
            assertEquals(0, child.exitValue(), "Confirmation browser failed");
        } finally {
            if (child.isAlive()) child.destroy();
        }
    }

    private static JsonNode await(AccountsApiTest client, String url, String seq, String expected,
            ControlledStrategyModel model) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(95);
        String prior = "";
        while (System.nanoTime() < deadline) {
            int calls = model.calls();
            for (var run : client.ok(client.call("GET", url, null)).path("items")) {
                if (!seq.equals(run.path("inputEventSeq").asText())) continue;
                String status = run.path("status").asText();
                if (!prior.equals(status)) System.out.println("APPROVAL_CHECK " + status + " calls=" + calls);
                prior = status;
                if (status.equals(expected)) return run;
                if (Set.of("failed","cancelled","succeeded","unknown","timed_out").contains(status))
                    fail("Unexpected terminal status " + status);
            }
            Thread.sleep(1200);
        }
        throw new AssertionError("Timed out waiting for " + expected);
    }
}
