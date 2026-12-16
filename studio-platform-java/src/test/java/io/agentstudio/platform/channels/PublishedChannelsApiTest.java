package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.applications.AgentApiKeys;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;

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
                                        f.actor,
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
        var accounts = new Accounts(f.db, true);
        var api =
                new WorkbenchFixture(accounts, f.resources, Set.of("http://127.0.0.1:5180"), false);
        external = new ExternalAgentApi(f.resources, f.published, accounts, 60, 5);
        api.externalAgents = external;
        api.publishedChannels = new PublishedChannelsApi(f.resources, f.published);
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
        request.uri(URI.create(base + "/api/agent-deployments/" + UUID.randomUUID() + "/runs"));
        assertEquals(
                404,
                client.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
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
            assertEquals(runtime.equals("agentscope"),
                    ExecutionLinks.matchesEngine(definition, "agentscope-service-java-2.0.4"));
        });
        assertTrue(ExecutionLinks.matchesEngine(node(Map.of()), "agentscope-service-java-2.0.4"));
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
        String other = node(new AgentApiKeys(f.resources).create(f.actor,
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
                                        f.actor,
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
