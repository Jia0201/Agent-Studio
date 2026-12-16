package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.channels.PublishedExecutionTest;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Controlled HTTP official-Service contract fixture; never invokes a live model or business MCP.
 */
class AgentTestingApiTest {
    @TempDir Path pins;
    PublishedExecutionTest f;
    AgentTestingApi api;
    String version;

    @BeforeEach
    void setup() throws Exception {
        f = new PublishedExecutionTest();
        f.pins = pins;
        f.setup();
        f.db.read(
                c -> {
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.applications.DesignDocumentsApiTest.jsonValue'");
                    return null;
                });
        f.publish(1, 0);
        version = node(f.publications.versions(f.actor, f.app)).at("/items/0/id").asText();
        api = new AgentTestingApi(f.resources, f.store, f.execution);
    }

    @AfterEach
    void stop() {
        if (api != null) api.close();
        if (f != null) f.stop();
    }

    ObjectNode suite(String input) {
        return (ObjectNode)
                node(
                        Map.of(
                                "name",
                                "Controlled suite",
                                "applicationId",
                                f.app,
                                "cases",
                                List.of(
                                        Map.of(
                                                "id",
                                                "case-1",
                                                "name",
                                                "First case",
                                                "input",
                                                input,
                                                "expectedText",
                                                "answer",
                                                "mustCall",
                                                List.of("controlled__lookup_order"),
                                                "mustNotCall",
                                                List.of("forbidden")))));
    }

    ObjectNode request(JsonNode suite) {
        return (ObjectNode)
                node(
                        Map.of(
                                "suiteVersionId",
                                suite.path("versionId").asText(),
                                "candidateVersionId",
                                version,
                                "confirmedRunCount",
                                1));
    }

    JsonNode save(String input) throws Exception {
        return api.save(f.actor, null, null, "save", suite(input));
    }

    void awaitIdle() throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!api.active.isEmpty() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(api.active.isEmpty(), "controlled dispatch exceeded budget");
    }

    JsonNode fresh(String batch) throws Exception {
        api.invalidate(f.actor, batch);
        return api.batch(f.actor, batch);
    }

    void append(String session, String type, Object payload) throws Exception {
        String upstream =
                f.execution
                        .session(f.actor.principal(), session)
                        .path("officialRuntimeSessionId")
                        .asText();
        var events = f.events.get(upstream);
        events.add(
                node(
                        Map.of(
                                "type",
                                type,
                                "seq",
                                events.size() + 1,
                                "createdAt",
                                System.currentTimeMillis(),
                                "payload",
                                payload)));
    }

    void complete(String session, boolean names) throws Exception {
        append(
                session,
                "agent.tool_use",
                names
                        ? Map.of("name", "controlled__lookup_order", "id", "controlled-tool-call")
                        : Map.of("id", "unknown-name"));
        append(session, "agent.message", Map.of("text", "Controlled answer"));
        append(session, "session.status_idle", Map.of());
    }

    @Test
    void suiteSaveAndHistoryAreVersionedIdempotentAndValidateConflictingAssertions()
            throws Exception {
        var saved = save("hello");
        assertEquals(json(saved), json(api.save(f.actor, null, null, "save", suite("hello"))));
        var edited = suite("different");
        api.save(f.actor, saved.path("id").asText(), 1L, "edit", edited);
        assertEquals(
                2, node(api.versions(f.actor, saved.path("id").asText())).path("items").size());
        assertEquals(
                "hello",
                node(api.versions(f.actor, saved.path("id").asText()))
                        .at("/items/1/cases/0/input")
                        .asText());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.save(
                                                f.actor,
                                                saved.path("id").asText(),
                                                1L,
                                                "stale",
                                                edited))
                        .status);
        var wrong = suite("hello");
        ((ArrayNode) wrong.at("/cases/0/mustNotCall")).add("controlled__lookup_order");
        assertEquals(
                "CONFLICTING_TOOL_ASSERTION",
                assertThrows(ConfigurationStore.Failure.class, () -> api.validateSuite(wrong))
                        .getMessage());
        ((ArrayNode) wrong.path("cases")).add(wrong.path("cases").get(0).deepCopy());
        assertThrows(ConfigurationStore.Failure.class, () -> api.validateSuite(wrong));
        assertEquals(0, f.turns.get());
    }

    @Test
    void actualExecutionLinksHttpTurnProducesRealRunAndToolAssertion() throws Exception {
        var saved = save("hello");
        var started = api.start(f.actor, "batch", request(saved));
        String batch = started.path("id").asText();
        awaitIdle();
        var running = fresh(batch);
        assertEquals(1, f.turns.get());
        assertEquals("running", running.at("/items/0/status").asText());
        String session = running.at("/items/0/sessionId").asText();
        assertFalse(running.at("/items/0/runId").asText().isBlank());
        complete(session, true);
        var done = fresh(batch);
        assertEquals("passed", done.at("/items/0/status").asText());
        assertEquals("succeeded", done.at("/items/0/runStatus").asText());
        assertEquals("controlled__lookup_order", done.at("/items/0/observedToolNames/0").asText());
        assertEquals(running.at("/items/0/runId"), done.at("/items/0/runId"));
        api.start(f.actor, "batch", request(saved));
        awaitIdle();
        assertEquals(1, f.turns.get());
    }

    @Test
    void candidateAndBaselineCasesStayPinnedAfterSuiteAndApplicationEdit() throws Exception {
        String baseline = version;
        f.store.save(f.actor.principal(), f.app, 1L, "new-config", f.definition("Second"));
        f.publish(2, 1);
        version = node(f.publications.versions(f.actor, f.app)).at("/items/0/id").asText();
        var saved = save("frozen input");
        var request = request(saved).put("baselineVersionId", baseline).put("confirmedRunCount", 2);
        var started = api.start(f.actor, "compare", request);
        api.save(
                f.actor,
                saved.path("id").asText(),
                1L,
                "edit-suite",
                suite("must not replace original"));
        f.store.save(f.actor.principal(), f.app, 2L, "third", f.definition("Third"));
        awaitIdle();
        var batch = fresh(started.path("id").asText());
        assertEquals(2, f.turns.get());
        assertEquals(2, batch.path("items").size());
        assertEquals(
                2,
                f.execution
                        .session(f.actor.principal(), batch.at("/items/0/sessionId").asText())
                        .path("configurationRevision")
                        .asLong());
        assertEquals(
                1,
                f.execution
                        .session(f.actor.principal(), batch.at("/items/1/sessionId").asText())
                        .path("configurationRevision")
                        .asLong());
        for (var events : f.events.values())
            assertEquals("frozen input", events.get(0).at("/payload/text").asText());
        assertEquals(saved.path("versionId"), batch.path("suiteVersionId"));
    }

    @Test
    void countMismatchMissingPublicationAndSameBaselineNeverDispatch() throws Exception {
        var saved = save("hello");
        assertEquals(
                "TEST_COUNT_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.start(
                                                f.actor,
                                                "count",
                                                request(saved).put("confirmedRunCount", 2)))
                        .getMessage());
        assertEquals(
                "TEST_APPLICATION_VERSION_NOT_FOUND",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.start(
                                                f.actor,
                                                "missing",
                                                request(saved)
                                                        .put(
                                                                "candidateVersionId",
                                                                UUID.randomUUID().toString())))
                        .getMessage());
        assertEquals(
                "TEST_BASELINE_EQUALS_CANDIDATE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.start(
                                                f.actor,
                                                "same",
                                                request(saved)
                                                        .put("baselineVersionId", version)
                                                        .put("confirmedRunCount", 2)))
                        .getMessage());
        assertEquals(0, f.turns.get());
        assertTrue(f.resources.list(f.actor, AgentTestingApi.BATCH).isEmpty());
    }

    @Test
    void concurrentDuplicateSubmissionCreatesOnlyOneBatchAndOneTurn() throws Exception {
        var saved = save("hello");
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<JsonNode> action = () -> api.start(f.actor, "identical", request(saved));
            var a = pool.submit(action);
            var b = pool.submit(action);
            assertEquals(
                    a.get(10, TimeUnit.SECONDS).path("id"), b.get(10, TimeUnit.SECONDS).path("id"));
            awaitIdle();
            assertEquals(1, f.turns.get());
            assertEquals(1, f.resources.list(f.actor, AgentTestingApi.BATCH).size());
            assertEquals(
                    409,
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () ->
                                            api.start(
                                                    f.actor,
                                                    "identical",
                                                    request(saved).put("confirmedRunCount", 2)))
                            .status);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void unknownTurnResultIsNeverAutomaticallyResentOnReadRetryOrRestart() throws Exception {
        var saved = save("unknown");
        var started = api.start(f.actor, "unknown-batch", request(saved));
        awaitIdle();
        int turns = f.turns.get();
        String batch = started.path("id").asText();
        assertEquals("unknown", fresh(batch).at("/items/0/status").asText());
        api.start(f.actor, "unknown-batch", request(saved));
        awaitIdle();
        assertEquals(turns, f.turns.get());
        api.close();
        api = new AgentTestingApi(f.resources, f.store, f.execution);
        assertEquals("unknown", api.batch(f.actor, batch).at("/items/0/status").asText());
        assertEquals(turns, f.turns.get());
        api.start(f.actor, "unknown-batch", request(saved));
        awaitIdle();
        assertEquals(turns, f.turns.get());
    }

    @Test
    void noStartupScanAndExplicitSameKeyCanContinueOnlyUnclaimedPlan() throws Exception {
        var saved = save("hello");
        api.dispatch.shutdownNow();
        assertEquals(
                "TEST_SUBMISSION_QUEUE_FULL",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.start(f.actor, "queued", request(saved)))
                        .getMessage());
        assertEquals(0, f.turns.get());
        String batch = f.resources.list(f.actor, AgentTestingApi.BATCH).get(0).path("id").asText();
        api.close();
        api = new AgentTestingApi(f.resources, f.store, f.execution);
        assertEquals("not_submitted", api.batch(f.actor, batch).at("/items/0/status").asText());
        assertEquals(0, f.turns.get());
        assertEquals(batch, api.start(f.actor, "queued", request(saved)).path("id").asText());
        awaitIdle();
        assertEquals(1, f.turns.get());
    }

    @Test
    void abandonedDurableClaimIsUnknownAndNotDispatchedAgain() throws Exception {
        var saved = save("hello");
        api.dispatch.shutdownNow();
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> api.start(f.actor, "crashed", request(saved)));
        String batch = f.resources.list(f.actor, AgentTestingApi.BATCH).get(0).path("id").asText();
        f.db.tx(
                c ->
                        f.resources.save(
                                c,
                                f.actor,
                                AgentTestingApi.DELIVERY,
                                null,
                                node(
                                        Map.of(
                                                "batchId",
                                                batch,
                                                "index",
                                                0,
                                                "phase",
                                                "claimed",
                                                "dispatcherId",
                                                "old-process",
                                                "sessionId",
                                                UUID.randomUUID().toString())),
                                null));
        api.close();
        api = new AgentTestingApi(f.resources, f.store, f.execution);
        assertEquals("unknown", api.batch(f.actor, batch).at("/items/0/status").asText());
        api.start(f.actor, "crashed", request(saved));
        awaitIdle();
        assertEquals(0, f.turns.get());
    }

    @Test
    void officialFailureCancellationAndMissingToolEvidenceCannotPass() throws Exception {
        var saved = save("hello");
        var started = api.start(f.actor, "run", request(saved));
        awaitIdle();
        String batch = started.path("id").asText(),
                session = fresh(batch).at("/items/0/sessionId").asText();
        complete(session, false);
        assertEquals("observation_unavailable", fresh(batch).at("/items/0/status").asText());
        append(
                session,
                "session.error",
                Map.of(
                        "error",
                        Map.of("code", "CONTROLLED_FAILED", "message", "Controlled failure")));
        assertEquals("failed", fresh(batch).at("/items/0/status").asText());
        append(session, "session.interrupted", Map.of("status", "interrupted"));
        assertEquals("cancelled", fresh(batch).at("/items/0/runStatus").asText());
    }

    @Test
    void officialEvidenceReadFailureIsNotAFalsePassedAssertion() throws Exception {
        var saved = save("hello");
        var started = api.start(f.actor, "read-fail", request(saved));
        awaitIdle();
        f.failObservation = true;
        assertEquals(
                "observation_unavailable",
                fresh(started.path("id").asText()).at("/items/0/status").asText());
        assertEquals(1, f.turns.get());
    }

    @Test
    void ownerTenantAndSpaceCannotReadOrSubmitAnotherUsersSuite() throws Exception {
        var saved = save("hello");
        var started = api.start(f.actor, "own", request(saved));
        awaitIdle();
        for (var actor :
                List.of(
                        new Accounts.Actor(
                                "other",
                                f.actor.spaceId(),
                                f.actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"),
                        new Accounts.Actor(
                                f.actor.userId(),
                                "other",
                                f.actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"),
                        new Accounts.Actor(
                                f.actor.userId(),
                                f.actor.spaceId(),
                                "other",
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"))) {
            assertEquals(
                    404,
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> api.batch(actor, started.path("id").asText()))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> api.start(actor, "foreign", request(saved)))
                            .status);
            assertEquals(
                    404,
                    assertThrows(ConfigurationStore.Failure.class, () -> api.list(actor, f.app))
                            .status);
        }
        assertEquals(1, f.turns.get());
    }

    @Test
    void repeatedBatchReadsUseShortCacheAndFailureRemainsExplicit() throws Exception {
        var saved = save("hello");
        String batch = api.start(f.actor, "cache", request(saved)).path("id").asText();
        awaitIdle();
        var first = fresh(batch);
        f.failObservation = true;
        assertEquals(first, api.batch(f.actor, batch));
        var unavailable = fresh(batch);
        assertEquals("observation_unavailable", unavailable.at("/items/0/status").asText());
        assertEquals(unavailable, api.batch(f.actor, batch));
        assertEquals(1, f.turns.get());
    }

    @Test
    void httpSuiteAndBatchEndpointsUseExistingPageContract() throws Exception {
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                x -> {
                    int status = 500;
                    Object body = Map.of("code", "CONTROLLED_HANDLER_FAILED");
                    try {
                        var result = api.handle(x, f.actor);
                        status = result == null ? 404 : result.status();
                        body = result == null ? Map.of() : result.body();
                    } catch (ConfigurationStore.Failure error) {
                        status = error.status;
                        body = Map.of("code", error.getMessage());
                    } catch (Exception ignored) {
                    }
                    byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(body);
                    x.sendResponseHeaders(status, bytes.length);
                    x.getResponseBody().write(bytes);
                    x.close();
                });
        server.start();
        try {
            var client = java.net.http.HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api";
            var create =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(base + "/agent-test-suites"))
                                    .header("Content-Type", "application/json")
                                    .header("Idempotency-Key", "http-suite")
                                    .POST(
                                            java.net.http.HttpRequest.BodyPublishers.ofString(
                                                    json(suite("hello"))))
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(201, create.statusCode(), create.body());
            var saved = ConfigurationStore.JSON.readTree(create.body());
            var listing =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base
                                                            + "/agent-applications/"
                                                            + f.app
                                                            + "/test-suites"))
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, listing.statusCode());
            assertEquals(
                    saved.path("id"),
                    ConfigurationStore.JSON.readTree(listing.body()).at("/items/0/id"));
            var start =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(base + "/agent-test-batches"))
                                    .header("Content-Type", "application/json")
                                    .header("Idempotency-Key", "http-batch")
                                    .POST(
                                            java.net.http.HttpRequest.BodyPublishers.ofString(
                                                    json(request(saved))))
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(202, start.statusCode(), start.body());
            awaitIdle();
            assertEquals(1, f.turns.get());
        } finally {
            server.stop(0);
        }
    }
}
