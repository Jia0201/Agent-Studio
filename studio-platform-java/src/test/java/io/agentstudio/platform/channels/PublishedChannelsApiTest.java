package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.applications.AgentApiKeys;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.config.ExternalStreamSettings;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.SkillPackagesApi;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;

class PublishedChannelsApiTest {
    @TempDir Path pins;
    PublishedExecutionTest f;
    ExternalAgentApi external;
    PlatformServer platform;
    HttpClient client = HttpClient.newHttpClient();
    String base, key, cookie, deployment;

    @BeforeEach
    void setup() throws Exception {
        f = new PublishedExecutionTest();
        f.pins = pins;
        f.setup();
        f.publish(1, 0);
        f.db.read(
                c -> {
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.channels.MobileHomesTest.jsonValue'");
                    return null;
                });
        startServer();
        cookie = Passwords.token();
        f.db.tx(
                c -> {
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_auth_session_view (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                            Passwords.digest(cookie),
                            f.actor.userId(),
                            f.actor.spaceId(),
                            now + 86400000,
                            now);
                    return null;
                });
        key =
                node(new AgentApiKeys(f.resources)
                                .create(
                                        f.actor, id(),
                                        node(
                                                Map.of(
                                                        "name",
                                                        "Controlled external",
                                                        "applicationIds",
                                                        List.of(f.app),
                                                        "expiresInDays",
                                                        7))))
                        .path("secret")
                        .asText();
        deployment = f.published.current(f.actor, f.app).at("/deployment/id").asText();
    }

    private void startServer() throws Exception {
        startServer(System::currentTimeMillis);
    }

    private void startServer(java.util.function.LongSupplier clock) throws Exception {
        var accounts = new Accounts(f.db, true);
        var api =
                new WorkbenchFixture(accounts, f.resources, Set.of("http://127.0.0.1:5180"), false);
        external = new ExternalAgentApi(f.resources, f.published, 60, ExternalStreamSettings.defaults(), clock);
        api.externalAgents = external;
        api.publishedChannels = new PublishedChannelsApi(f.published);
        api.agentApplications = new AgentApplicationsApi(f.store, f.resources, f.execution);
        platform = new PlatformServer(0, f.store, Map.of(), f.execution, api.build());
        platform.start();
        base = "http://127.0.0.1:" + platform.port();
    }

    @AfterEach
    void close() {
        if (platform != null) platform.close();
        if (f != null) f.stop();
    }

    String url() {
        return base + "/agent/chat_stream/" + f.actor.spaceId() + "/" + f.app;
    }

    HttpResponse<String> post(String url, String authorization, String idempotency, JsonNode body)
            throws Exception {
        var b =
                HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", "application/json")
                        .header("Idempotency-Key", idempotency);
        if (authorization != null) b.header("Authorization", authorization);
        return client.send(
                b.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void publishedWebRunsUseFormalVersionAndEnforceCookieAndSpaceOwnership() throws Exception {
        var request =
                HttpRequest.newBuilder(
                                URI.create(base + "/api/agent-deployments/" + deployment + "/runs"))
                        .header("Cookie", "studio_session=" + cookie)
                        .header("Origin", "http://127.0.0.1:5180")
                        .header("X-Studio-Request", "1")
                        .header("Content-Type", "application/json")
                        .header("Idempotency-Key", "web-first")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"input\":\"hello\"}"));
        var first = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(202, first.statusCode(), first.body());
        var response = ConfigurationStore.JSON.readTree(first.body());
        assertTrue(response.path("accepted").asBoolean());
        assertEquals("web-first", response.at("/receipt/studio/requestKey").asText());
        assertFalse(response.path("applicationVersionId").asText().isEmpty());
        assertEquals(1, f.turns.get());
        assertEquals(
                202,
                client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(1, f.turns.get());
        assertTrue(first.headers().firstValue("Preference-Applied").isEmpty());
        request.header("Prefer", "respond-async");
        var async = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(202, async.statusCode(), async.body());
        assertEquals("respond-async", async.headers().firstValue("Preference-Applied").orElseThrow());
        var replay = ConfigurationStore.JSON.readTree(async.body());
        assertEquals(response.get("sessionId"), replay.get("sessionId"));
        assertEquals(response.get("receipt"), replay.get("receipt"));
        assertTrue(replay.path("run").isNull());
        assertEquals(1, f.turns.get());
        request.uri(URI.create(base + "/api/agent-deployments/" + UUID.randomUUID() + "/runs"));
        assertEquals(
                404,
                client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(1, f.turns.get());
    }

    private JsonNode workbench(String method, String route, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/api/agent-applications/" + f.app + route))
                .header("Cookie", "studio_session=" + cookie)
                .header("Origin", "http://127.0.0.1:5180").header("X-Studio-Request", "1")
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        var result = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, result.statusCode(), result.body());
        return ConfigurationStore.JSON.readTree(result.body());
    }

    @Test
    void plazaOnlyListsAndDeletesItsCurrentReleaseWithNoScriptPermissions() throws Exception {
        String filter = "?deploymentId=" + deployment;
        var published = f.published.send(f.actor, f.app, null, "not web", "channel");
        var debug = f.execution.createDebugSession(f.actor.principal(), f.app, 1L, "personal", null);
        var request = HttpRequest.newBuilder(URI.create(base + "/api/agent-deployments/" + deployment + "/runs"))
                .header("Cookie", "studio_session=" + cookie)
                .header("Origin", "http://127.0.0.1:5180").header("X-Studio-Request", "1")
                .header("Prefer", "respond-async")
                .header("Content-Type", "application/json").header("Idempotency-Key", "from-web")
                .POST(HttpRequest.BodyPublishers.ofString(json(Map.of("input", "hello")))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(202, response.statusCode(), response.body());
        String id = ConfigurationStore.JSON.readTree(response.body()).path("sessionId").asText();
        assertTrue(f.execution.plazaSession(f.actor.principal(), id));
        assertFalse(f.execution.debugSession(f.actor.principal(), id));
        assertFalse(f.execution.pythonSession(f.actor.principal(), id, f.app, 1L));
        String firstKey = ConfigurationStore.hash("published:" + f.app + ":"
                + ConfigurationStore.hash("web:" + deployment + ":from-web"));
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ConfigurationStore.Failure.class,
                () -> f.execution.createDebugSession(f.actor.principal(), f.app, 1L, firstKey, null)).getMessage());
        var items = workbench("GET", "/sessions" + filter + "&page=1&pageSize=10", 200);
        assertEquals(1, items.path("total").asInt());
        assertEquals(id, items.at("/items/0/sessionId").asText());
        assertTrue(items.at("/items/0/summaryPending").asBoolean());
        var summary = workbench("GET", "/sessions/" + id + filter, 200);
        assertEquals("SESSION_ACTIVE", summary.path("deleteBlockedReason").asText());
        items = workbench("GET", "/sessions" + filter + "&page=1&pageSize=10", 200);
        var run = workbench("GET", "/runs" + filter + "&sessionId=" + id, 200).at("/items/0");
        assertEquals(run.path("id"), items.at("/items/0/lastRunId"));
        assertEquals(run.path("traceId"), items.at("/items/0/traceId"));
        assertEquals(debug.get("id"), workbench("GET", "/sessions", 200).at("/items/0/sessionId"));
        workbench("GET", "/sessions?deploymentId=" + UUID.randomUUID(), 404);
        workbench("GET", "/sessions/" + id, 404);
        workbench("GET", "/sessions/" + debug.get("id").asText() + filter, 404);
        workbench("GET", "/runs?sessionId=" + id, 404);
        workbench("GET", "/runs" + filter + "&sessionId=" + debug.get("id").asText(), 404);
        workbench("DELETE", "/sessions/" + id, 404);
        workbench("DELETE", "/sessions/" + published.get("sessionId").asText() + filter, 404);
        workbench("DELETE", "/sessions/" + id + filter, 409);
        assertThrows(ConfigurationStore.Failure.class, () -> f.published.send(f.actor, f.app, id, "bad", "cross"));
        var link = f.execution.session(f.actor.principal(), id);
        f.events.get(link.get("officialRuntimeSessionId").asText()).add(node(Map.of(
                "type", "session.status_idle", "seq", 3, "payload", Map.of())));
        assertTrue(workbench("DELETE", "/sessions/" + id + filter, 200).path("deleted").asBoolean());
        assertEquals(0, workbench("GET", "/sessions" + filter, 200).path("total").asInt());
        workbench("GET", "/runs" + filter + "&sessionId=" + id, 404);
        var replay = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(409, replay.statusCode(), replay.body());
        assertEquals("SESSION_DELETED", ConfigurationStore.JSON.readTree(replay.body()).path("error").asText());
        assertEquals(2, f.turns.get());
    }

    @Test
    void plazaCannotContinueOrReadAFormerReleaseThroughSameDeployment() throws Exception {
        var sent = f.published.sendPlaza(f.actor, null, "hello", "first", deployment, null, false);
        String id = sent.get("sessionId").asText();
        f.store.save(f.actor.principal(), f.app, 1L, "edit", f.definition("Second"));
        f.publish(2, 1);
        assertFalse(f.execution.plazaSession(f.actor.principal(), id));
        assertEquals(0, workbench("GET", "/sessions?deploymentId=" + deployment, 200).path("total").asInt());
        workbench("GET", "/sessions/" + id + "?deploymentId=" + deployment, 404);
        workbench("DELETE", "/sessions/" + id + "?deploymentId=" + deployment, 404);
        workbench("GET", "/runs?sessionId=" + id + "&deploymentId=" + deployment, 404);
        assertThrows(ConfigurationStore.Failure.class,
                () -> f.published.sendPlaza(f.actor, id, "no", "new", deployment, null, false));
        assertEquals(1, f.turns.get());
    }

    @Test
    void plazaAndExternalFilesStayEnabledOnPreviouslyManagedRevisions() throws Exception {
        platform.close();
        f.execution = ChannelFileFixture.downloads(f.resources, f.store);
        f.execution.sessionFiles(new SessionFiles(f.resources, new SkillPackagesApi.Blobs() {
            public void put(String key, byte[] bytes) { fail("metadata check cannot upload"); }
            public byte[] get(String key) { throw new AssertionError("metadata check cannot download"); }
        }, true));
        f.published = new PublishedExecution(f.store, f.resources, f.execution, f.publications);
        startServer();
        var root = base + "/api/agent-deployments/" + deployment;
        var capability = HttpRequest.newBuilder(URI.create(root + "/agent-session-files")).GET();
        assertEquals(401, client.send(capability.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        capability.header("Cookie", "studio_session=" + cookie);
        var draft = (com.fasterxml.jackson.databind.node.ObjectNode) f.definition("Managed");
        draft.putObject("execution").put("mode", "plan").put("collaboration", "single")
                .put("leader", "").put("replan", false).put("showProgress", true).put("shareProgress", false)
                .put("discussion", false).put("review", false).put("reassign", false).put("maxIterations", 4)
                .put("timeoutSeconds", 10).put("maxTokens", "").put("steps", 4)
                .put("replans", 0).put("parallelism", 1).put("rounds", 2);
        var fixed = f.store.save(f.actor.principal(), f.app, 1L, "edited", draft);
        var before = client.send(capability.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, before.statusCode(), before.body());
        assertEquals(node(Map.of("enabled", true, "scriptFiles", true)), ConfigurationStore.JSON.readTree(before.body()));
        var externalFiles = HttpRequest.newBuilder(URI.create(url() + "/agent-session-files"))
                .header("Authorization", "Bearer " + key).GET().build();
        var beforeExternal = client.send(externalFiles, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, beforeExternal.statusCode(), beforeExternal.body());
        assertEquals(ConfigurationStore.JSON.readTree(before.body()), ConfigurationStore.JSON.readTree(beforeExternal.body()));
        assertNotNull(f.published.currentFiles(f.actor, f.app, false));
        f.publish(2, 1);
        var after = client.send(capability.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, after.statusCode(), after.body());
        assertEquals(ConfigurationStore.JSON.readTree(before.body()), ConfigurationStore.JSON.readTree(after.body()));
        var afterExternal = client.send(externalFiles, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, afterExternal.statusCode(), afterExternal.body());
        assertEquals(ConfigurationStore.JSON.readTree(after.body()), ConfigurationStore.JSON.readTree(afterExternal.body()));
        assertNotNull(f.published.currentFiles(f.actor, f.app, false));

        var bridge = new GrantedExperienceExecution(f.store, f.execution);
        var owner = f.actor.principal();
        var consumer = new WorkspacePrincipal(owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
        var grant = new GrantedExperienceExecution.Grant(owner, f.app, 2, fixed.get("contentSha256").asText(),
                UUID.randomUUID().toString(), null);
        assertNotNull(bridge.currentFiles(grant, consumer));
        assertThrows(ConfigurationStore.Failure.class, () -> bridge.currentFiles(grant, owner));
        var invalid = new GrantedExperienceExecution.Grant(owner, f.app, 2, "0".repeat(64), grant.publicationId(), grant.engine());
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> bridge.currentFiles(invalid, consumer)).getMessage());
        var upload = bridge.files(node(Map.of("attachments", List.of(Map.of(
                "name", "sample.txt", "contentBase64", "YWJj")))));
        assertEquals(1, upload.size());
        f.execution.checkPublishedAttachments(fixed, upload);
        f.execution.checkPublishedAttachments(fixed, f.execution.files(node(Map.of("fileAccess", true))));
        // Checking a capability must not start a session or dispatch a turn.
        assertEquals(0, f.turns.get());
        assertTrue(f.events.isEmpty());
        assertTrue(f.db.read(c -> rows(c, "SELECT session_id FROM studio_agent_session_view")).isEmpty());
    }

    @Test
    void changedKeyGovernsPublishedAgentRequestsAndStopsDispatchAfterRemoval() throws Exception {
        platform.close();
        startServer(() -> 1_001L);
        var keys = new AgentApiKeys(f.resources);
        var keyId = keys.authorize(key, f.actor.spaceId(), f.app).keyId();
        var token = "Bearer " + key;
        var body = node(Map.of("input", "hello"));
        var files = HttpRequest.newBuilder(URI.create(url() + "/agent-session-files"))
                .header("Authorization", token).GET().build();
        keys.update(f.actor, keyId, id(), node(Map.of("name", "长期服务", "applicationIds", List.of(f.app),
                "requestsPerSecond", 1, "revision", 1, "expiresInDays", 0)));
        assertEquals(200, client.send(files, HttpResponse.BodyHandlers.ofString()).statusCode());
        var limited = post(url(), token, "limited", body);
        assertEquals(429, limited.statusCode());
        assertEquals("1", limited.headers().firstValue("Retry-After").orElseThrow());
        assertEquals(429, post(url() + "/approval/" + id() + "/" + id(), token, "approval", body).statusCode());
        assertEquals(0, f.turns.get());
        keys.update(f.actor, keyId, id(), node(Map.of("name", "长期服务", "applicationIds", List.of(f.app),
                "requestsPerSecond", 2, "revision", 2)));
        assertEquals(200, post(url(), token, "allowed", body).statusCode());
        assertEquals(1, f.turns.get());
        assertEquals(429, post(url(), token, "allowed", body).statusCode());
        var other = f.store.save(f.actor.principal(), null, null, id(), f.definition("Other")).path("id").asText();
        keys.update(f.actor, keyId, id(), node(Map.of("name", "变更授权", "applicationIds", List.of(other),
                "requestsPerSecond", 30, "revision", 3)));
        assertEquals(403, post(url(), token, "denied", body).statusCode());
        keys.delete(f.actor, keyId);
        assertEquals(401, post(url(), token, "deleted", body).statusCode());
        assertEquals(401, client.send(files, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(1, f.turns.get());
    }

    @Test
    void externalFilesAuthenticateAndDisabledUploadsNeverDispatch() throws Exception {
        var endpoint = URI.create(url() + "/agent-session-files");
        var request = HttpRequest.newBuilder(endpoint).GET();
        assertEquals(401, client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        request.header("Authorization", "Bearer " + key);
        var capability = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, capability.statusCode());
        assertEquals(node(Map.of("enabled", false, "scriptFiles", false)),
                ConfigurationStore.JSON.readTree(capability.body()));
        assertEquals(409, post(url(), "Bearer " + key, "with-files",
                node(Map.of("input","hello", "fileAccess",true))).statusCode());
        assertEquals(0, f.turns.get());
    }

    @Test
    void pinnedRuntimeMustMatchTheSessionEngineForAllThreeFrameworks() {
        var engines = Map.of("agentscope", "agentscope-service-java-2.0.5",
                "pi", "pi-agent-java-0.1.0", "google-adk", "google-adk-java-1.16.0");
        engines.forEach((runtime, expected) -> {
            var definition = node(Map.of("runtime", runtime));
            engines.values().forEach(actual -> assertEquals(
                    expected.equals(actual), ExecutionLinks.matchesEngine(definition, actual)));
            assertFalse(ExecutionLinks.matchesEngine(definition, "agentscope-service-java-2.0.4"));
        });
        assertFalse(ExecutionLinks.matchesEngine(node(Map.of()), "agentscope-service-java-2.0.4"));
    }

    @Test
    void projectedFilesKeepOnlyMetadataAndMatchTheAcknowledgedRun() {
        var receipt = node(Map.of("runId", "current", "inputEventSeq", "4", "inputEventId", "event"));
        var other = node(Map.of("id", "unrelated", "inputEventSeq", "4", "inputEventId", "event"));
        assertFalse(PublishedExecution.matchesReceipt(receipt, other));
        var run = ConfigurationStore.JSON.createObjectNode().put("id", "current")
                .put("inputEventSeq", "4").put("inputEventId", "event");
        assertTrue(PublishedExecution.matchesReceipt(receipt, run));
        var metadata = Map.of("id", "id", "name", "demo.txt", "size", 3, "sha256", "a".repeat(64));
        var safe = ConfigurationStore.JSON.createObjectNode();
        for (String k : List.of("attachments", "generatedFiles")) {
            var part = run.putArray(k).addObject();
            part.setAll((com.fasterxml.jackson.databind.node.ObjectNode) node(metadata));
            part.put("contentBase64", "excluded").put("path", "excluded");
        }
        ChannelFiles.project(run, safe);
        assertEquals(node(List.of(metadata)), safe.path("attachments"));
        assertEquals(node(List.of(metadata)), safe.path("generatedFiles"));
    }

    @Test
    void externalDownloadBoundToOriginalKeyAndApplicationEvenForSameAccount() throws Exception {
        var access = external.authenticate("Bearer " + key, f.actor.spaceId(), f.app);
        var sent = external.send(access, f.app, "with-file", node(Map.of("input", "hello")));
        platform.close();
        f.execution = ChannelFileFixture.downloads(f.resources, f.store);
        f.published = new PublishedExecution(f.store, f.resources, f.execution, f.publications);
        startServer();
        String suffix = ChannelFileFixture.attach(f.resources, f.execution, f.actor.principal(),
                sent.path("sessionId").asText(), sent.at("/run/id").asText());
        var url = URI.create(url() + "/agent-session-files" + suffix);
        var get = HttpRequest.newBuilder(url).header("Authorization", "Bearer " + key).GET();
        var response = client.send(get.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("abc", response.body());
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertTrue(response.headers().firstValue("Content-Disposition").orElseThrow().startsWith("attachment"));
        String other = node(new AgentApiKeys(f.resources).create(f.actor, id(),
                node(Map.of("name", "Separate", "applicationIds", List.of(f.app), "expiresInDays", 7))))
                .path("secret").asText();
        assertEquals(404, client.send(get.setHeader("Authorization", "Bearer " + other).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        new AgentApiKeys(f.resources).revoke(f.actor, access.keyId());
        assertEquals(401, client.send(get.setHeader("Authorization", "Bearer " + key).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    @Test
    void externalSseExposesOnlySafeResultsAndResumeNeverRepeatsPaidTurn() throws Exception {
        var access = external.authenticate("Bearer " + key, f.actor.spaceId(), f.app);
        var sent = external.send(access, f.app, "external-first", node(Map.of("input", "hello")));
        String session = sent.path("sessionId").asText();
        f.resources.db.read(c -> {
            assertNotNull(one(c, """
                    SELECT session_id FROM studio_agent_delivery_view WHERE tenant_id=? AND workspace_id=?
                      AND user_id=? AND session_id=? AND request_key=? AND delivery_status='acknowledged'
                    """, f.actor.tenantId(), f.actor.spaceId(), f.actor.userId(), session,
                    "origin:external:" + access.keyId()));
            assertNull(one(c, "SELECT id FROM studio_res_item_view WHERE owner_id=? AND kind='external-session'",
                    f.actor.userId()));
            return null;
        });
        String official =
                f.execution
                        .session(f.actor.principal(), session)
                        .path("officialSessionId")
                        .asText();
        var raw = f.events.get(official);
        raw.add(
                node(
                        Map.of(
                                "type",
                                "agent.tool_use",
                                "seq",
                                raw.size() + 1,
                                "payload",
                                Map.of(
                                        "name",
                                        "private_tool",
                                        "input",
                                        Map.of("secret", "must-not-leak")))));
        raw.add(
                node(
                        Map.of(
                                "type",
                                "agent.message",
                                "seq",
                                raw.size() + 1,
                                "payload",
                                Map.of("text", "Controlled reply"))));
        raw.add(
                node(
                        Map.of(
                                "type",
                                "session.status_idle",
                                "seq",
                                raw.size() + 1,
                                "payload",
                                Map.of())));
        var response =
                post(url(), "Bearer " + key, "external-first", node(Map.of("input", "hello")));
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("event: run.completed"));
        assertTrue(response.body().contains("Controlled reply"));
        assertFalse(response.body().contains("must-not-leak"));
        assertFalse(response.body().contains("private_tool"));
        assertFalse(response.body().contains("officialEvent"));
        assertEquals(1, f.turns.get());
        var resumed =
                post(
                        url(),
                        "Bearer " + key,
                        "external-first",
                        node(Map.of("input", "hello", "after", Integer.toString(raw.size()))));
        assertEquals(200, resumed.statusCode());
        assertFalse(resumed.body().contains("event: message.completed"));
        assertEquals(1, f.turns.get());
        assertEquals(
                409,
                post(url(), "Bearer " + key, "external-first", node(Map.of("input", "changed")))
                        .statusCode());
        assertEquals(1, f.turns.get());
    }

    @Test
    void keysCannotReadEachOthersSessionsOrActAsCookieAndRevocationTakesEffect() throws Exception {
        var a = external.authenticate("Bearer " + key, f.actor.spaceId(), f.app);
        var sent = external.send(a, f.app, "one", node(Map.of("input", "hello")));
        String session = sent.path("sessionId").asText();
        String other =
                node(new AgentApiKeys(f.resources)
                                .create(
                                        f.actor, id(),
                                        node(
                                                Map.of(
                                                        "name",
                                                        "Other",
                                                        "applicationIds",
                                                        List.of(f.app),
                                                        "expiresInDays",
                                                        7))))
                        .path("secret")
                        .asText();
        assertEquals(
                404,
                post(
                                url(),
                                "Bearer " + other,
                                "stolen",
                                node(Map.of("input", "hello", "sessionId", session)))
                        .statusCode());
        assertEquals(1, f.turns.get());
        assertEquals(
                401, post(url(), null, "anonymous", node(Map.of("input", "hello"))).statusCode());
        var management =
                client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/auth/me"))
                                .header("Authorization", "Bearer " + key)
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(401, management.statusCode());
        new AgentApiKeys(f.resources).revoke(f.actor, a.keyId());
        assertEquals(
                401,
                post(url(), "Bearer " + key, "revoked", node(Map.of("input", "hello")))
                        .statusCode());
    }

    @Test
    void unknownSubmissionIsNotRetriedAndPendingStreamClosesWithoutCancellation() throws Exception {
        var first = post(url(), "Bearer " + key, "unknown", node(Map.of("input", "unknown")));
        assertEquals(409, first.statusCode(), first.body());
        int count = f.turns.get();
        assertEquals(
                409,
                post(url(), "Bearer " + key, "unknown", node(Map.of("input", "unknown")))
                        .statusCode());
        assertEquals(count, f.turns.get());
        var pending = post(url(), "Bearer " + key, "pending", node(Map.of("input", "hello")));
        assertEquals(200, pending.statusCode());
        assertTrue(pending.body().contains("event: run.pending"));
        assertEquals(0, f.cancelled.get());
        assertTrue(external.connections.isEmpty());
    }

    @Test
    void boundedConnectionsAndMalformedInputDoNotConsumeAProviderTurn() throws Exception {
        for (int i = 0; i < 4; i++) external.acquire("one");
        assertEquals(
                429,
                assertThrows(ConfigurationStore.Failure.class, () -> external.acquire("one"))
                        .status);
        for (int i = 0; i < 4; i++) external.release("one");
        assertTrue(external.connections.isEmpty());
        assertEquals(
                400,
                post(
                                url() + "?token=not-accepted",
                                "Bearer " + key,
                                "query",
                                node(Map.of("input", "hello")))
                        .statusCode());
        assertEquals(
                400,
                post(
                                url(),
                                "Bearer " + key,
                                "cursor",
                                node(Map.of("input", "hello", "after", "bad")))
                        .statusCode());
        assertEquals(0, f.turns.get());
    }
}
