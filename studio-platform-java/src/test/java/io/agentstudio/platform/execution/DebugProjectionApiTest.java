package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Actual cookie-authenticated HTTP and H2; runtime events come from a controlled service fixture.
 */
class DebugProjectionApiTest {
    static final String ORIGIN = "http://127.0.0.1:5180";
    @TempDir Path pins;
    AgentApplicationsApiTest fixture;
    PlatformServer server;
    HttpServer upstream;
    LegacyExecutionProjection projection;
    ArrayNode raw = ConfigurationStore.JSON.createArrayNode();
    String session = UUID.randomUUID().toString(),
            run = UUID.randomUUID().toString(),
            attempt = UUID.randomUUID().toString(),
            app;
    HttpClient manager, anonymous = HttpClient.newHttpClient();
    AtomicInteger runtimeReads = new AtomicInteger();

    @BeforeEach
    void setup() throws Exception {
        fixture = new AgentApplicationsApiTest();
        fixture.setup();
        var saved =
                fixture.store.save(
                        fixture.actor.principal(),
                        null,
                        null,
                        "debug-config",
                        ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION));
        app = saved.path("id").asText();
        addSession(session);
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(
                "/",
                x -> {
                    runtimeReads.incrementAndGet();
                    byte[] body = ConfigurationStore.JSON.writeValueAsBytes(raw);
                    x.sendResponseHeaders(200, body.length);
                    x.getResponseBody().write(body);
                    x.close();
                });
        upstream.start();
        var scope =
                node(
                        List.of(
                                Map.of(
                                        "tenantId",
                                        fixture.actor.tenantId(),
                                        "workspaceId",
                                        fixture.actor.spaceId(),
                                        "userId",
                                        fixture.actor.userId(),
                                        "officialTenant",
                                        "controlled",
                                        "officialNamespace",
                                        "debug")));
        var official =
                new OfficialServiceClient(
                                URI.create("http://127.0.0.1:" + upstream.getAddress().getPort()),
                                "controlled-token",
                                scope)
                        .runtime(
                                URI.create("http://127.0.0.1:" + upstream.getAddress().getPort()),
                                "controlled-internal-token-at-least-32-characters");
        var links =
                new ExecutionLinks(
                        fixture.db.source,
                        fixture.store,
                        CompilerFixture.create(node(Map.of()), pins),
                        official);
        projection = new LegacyExecutionProjection(fixture.db, fixture.store, links);
        var account =
                new WorkbenchFixture(
                        new Accounts(fixture.db, true), fixture.resources, Set.of(ORIGIN), false);
        account.agentApplications =
                new AgentApplicationsApi(fixture.store, fixture.resources, links);
        server = new PlatformServer(0, fixture.store, Map.of(), links, account.build());
        server.start();
        manager =
                HttpClient.newBuilder()
                        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                        .build();
        var captcha = response(200, send(manager, "GET", "/api/auth/captcha", null));
        response(
                200,
                send(
                        manager,
                        "POST",
                        "/api/auth/login/password",
                        Map.of(
                                "phone",
                                "19900000301",
                                "password",
                                "Controlled-password-only",
                                "challengeId",
                                captcha.path("challengeId").asText(),
                                "captcha",
                                "T3ST")));
    }

    @AfterEach
    void close() throws Exception {
        if (server != null) server.close();
        if (upstream != null) upstream.stop(0);
        if (fixture != null)
            fixture.db.read(
                    c -> {
                        c.createStatement().execute("SHUTDOWN");
                        return null;
                    });
    }

    void addSession(String id) throws Exception {
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_agent_session_view"
                                + " (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,created_at,official_session_id,official_runtime_session_id)"
                                + " VALUES (?,?,?,?,?,1,'agentscope-service-java-2.0.4',?,?,?)",
                            fixture.actor.tenantId(),
                            fixture.actor.spaceId(),
                            fixture.actor.userId(),
                            id,
                            app,
                            "2026-11-02T00:00:00Z",
                            "official-" + id,
                            "runtime-" + id);
                    return null;
                });
    }

    ObjectNode add(String type, Object payload) {
        var e =
                raw.addObject()
                        .put("id", UUID.randomUUID().toString())
                        .put("type", type)
                        .put("seq", Integer.toString(raw.size()))
                        .put("createdAt", 1000L * raw.size());
        e.set("payload", node(payload));
        return e;
    }

    void started() {
        add(
                "session.run_started",
                Map.of(
                        "run_id",
                        run,
                        "attempt_id",
                        attempt,
                        "turn_id",
                        "controlled-turn",
                        "dispatch_generation",
                        2,
                        "agent_task_id",
                        "controlled-task"));
    }

    HttpResponse<String> send(HttpClient client, String method, String path, Object body)
            throws Exception {
        var b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                        .header("Content-Type", "application/json");
        if (!method.equals("GET")) b.header("Origin", ORIGIN).header("X-Studio-Request", "1");
        return client.send(
                b.method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(json(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    JsonNode response(int expected, HttpResponse<String> actual) throws Exception {
        assertEquals(expected, actual.statusCode(), actual.body());
        return ConfigurationStore.JSON.readTree(actual.body());
    }

    private ObjectNode gatewayStart(String id, ApplicationRuntime runtime, String version) {
        var start = add("session.run_started", Map.of("run_id", id, "runtime", runtime.id,
                "engine", runtime.engine, "isolation", "execution")).put("runId", id).put("run_id", id);
        if (version != null) ((ObjectNode) start.get("payload")).put("application_version_id", version);
        add("session.status_idle", Map.of("run_id", id));
        return start;
    }

    @Test
    void reboundChatProjectsEachAdmissionWithoutChangingTheCurrentBinding() throws Exception {
        var actor = fixture.actor;
        var owner = actor.principal();
        String old = UUID.randomUUID().toString(), current = UUID.randomUUID().toString();
        var definition = (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        definition.putObject("presentation").put("versionId", old).put("kind", "single")
                .put("templateKey", "single").put("goal", "").putObject("members");
        fixture.store.save(owner, app, 1L, "old", definition.deepCopy());
        definition.put("runtime", "google-adk").put("name", "新版");
        ((ObjectNode) definition.get("presentation")).put("versionId", current);
        fixture.store.save(owner, app, 2L, "current", definition.deepCopy());
        String gateway = "exec_" + "1".repeat(32);
        fixture.db.tx(c -> update(c, "UPDATE studio_agent_session_view SET configuration_revision=3,"
                + " engine=?,official_session_id=?,official_runtime_session_id=? WHERE session_id=?",
                ApplicationRuntime.GOOGLE_ADK.engine, gateway, gateway, session));
        var reads = new AtomicInteger();
        var store = new ConfigurationStore(fixture.db.source) {
            @Override public Revision byVersion(WorkspacePrincipal principal, String version) throws Exception {
                reads.incrementAndGet();
                return super.byVersion(principal, version);
            }
        };
        var origin = URI.create("http://127.0.0.1:" + upstream.getAddress().getPort());
        var client = new OfficialServiceClient(origin, UUID.randomUUID().toString(),
                ConfigurationStore.JSON.createArrayNode(), 4, new ServiceOrigins(Map.of()))
                .dynamicScopes("default").runtime(origin, UUID.randomUUID().toString());
        var links = new ExecutionLinks(fixture.db.source, store, null, client);
        var history = new LegacyExecutionProjection(fixture.db, store, links);
        var start = gatewayStart(run, ApplicationRuntime.AGENTSCOPE, old);
        gatewayStart(UUID.randomUUID().toString(), ApplicationRuntime.AGENTSCOPE, old);
        gatewayStart(UUID.randomUUID().toString(), ApplicationRuntime.PI_NATIVE, null);
        String latest = UUID.randomUUID().toString();
        gatewayStart(latest, ApplicationRuntime.GOOGLE_ADK, current);
        var all = history.sessionRuns(actor, session);
        assertEquals(1, reads.get());
        assertEquals(old, all.at("/0/applicationVersionId").textValue());
        assertEquals("客服", all.at("/0/presentation/name").textValue());
        assertEquals(ApplicationRuntime.AGENTSCOPE.engine, all.at("/0/engine").textValue());
        assertEquals(ApplicationRuntime.PI_NATIVE.engine, all.at("/2/engine").textValue());
        assertEquals("", all.at("/2/applicationVersionId").textValue());
        assertEquals("not_captured", all.at("/2/capture/applicationVersionId").textValue());
        assertEquals(all.get(3), history.locate(actor, session, latest, null));
        assertEquals(1, reads.get());
        assertEquals(all.get(0), history.locateTrace(actor, session, OfficialRunExport.traceId(owner, session, run)));
        var events = (JsonNode) history.workbenchEvents(actor, session, run, "0");
        assertEquals(all.get(0), events.get("run"));
        assertEquals(2, events.get("items").size());
        for (var event : events.get("items"))
            assertEquals(ApplicationRuntime.AGENTSCOPE.engine, event.path("sourceId").textValue());
        assertEquals(ApplicationRuntime.GOOGLE_ADK.engine, links.session(owner, session).path("engine").textValue());
        ((ObjectNode) start.get("payload")).remove("application_version_id");
        var legacy = (JsonNode) history.workbenchEvents(actor, session, run, "0");
        assertEquals("", legacy.at("/run/applicationVersionId").textValue());
        assertEquals(ApplicationRuntime.AGENTSCOPE.engine, legacy.at("/items/0/sourceId").textValue());
        ((ObjectNode) start.get("payload")).put("application_version_id", current);
        assertEquals(502, assertThrows(ConfigurationStore.Failure.class,
                () -> history.locate(actor, session, run, null)).status);
        String foreign = UUID.randomUUID().toString();
        ((ObjectNode) definition.get("presentation")).put("versionId", foreign);
        definition.put("runtime", "agentscope");
        fixture.store.save(owner, null, null, "other-app", definition);
        ((ObjectNode) start.get("payload")).put("application_version_id", foreign);
        assertEquals(502, assertThrows(ConfigurationStore.Failure.class,
                () -> history.locate(actor, session, run, null)).status);
        assertEquals(all.get(3), history.locate(actor, session, latest, null));
    }

    @Test
    void scopedRuntimeReadExportsOnlyAfterActualEndWithoutExtraReads() throws Exception {
        var observed = new LinkedBlockingQueue<JsonNode>();
        upstream.createContext("/v1/spans", x -> {
            try (x) {
                observed.add(ConfigurationStore.JSON.readTree(x.getRequestBody()));
                x.sendResponseHeaders(200, -1);
            }
        });
        var actor = fixture.actor;
        var config = OfficialRunExportTest.config(pins, upstream.getAddress().getPort(), actor.principal());
        try (var exporter = new OfficialRunExport(config, StudioExecutors.from(config))) {
            projection.execution.observations(exporter);
            started();
            add("agent.message", Map.of("text", "private answer"));
            add("session.status_idle", Map.of());
            projection.sessionRuns(actor, session);
            long end = System.currentTimeMillis();
            ((ObjectNode) raw.get(0)).put("occurred_at", end - 17);
            ((ObjectNode) raw.get(2)).put("occurred_at", end);
            projection.execution.runtimeEvents(actor.principal(), session, "1");
            assertNull(observed.poll(100, TimeUnit.MILLISECONDS));
            projection.sessionRuns(actor, session);
            var request = observed.poll(5, TimeUnit.SECONDS);
            assertNotNull(request);
            assertEquals(run, request.at("/spans/0/run_id").asText());
            assertEquals(OfficialRunExport.traceId(actor.principal(), session, run),
                    request.at("/spans/0/trace_id").asText());
            assertEquals(attempt, request.at("/spans/0/attributes/studio.attempt_id").asText());
            assertFalse(request.toString().contains("private answer"));
            projection.sessionRuns(actor, session);
            assertNull(observed.poll(100, TimeUnit.MILLISECONDS));
            assertEquals(4, runtimeReads.get());
        }
    }

    @Test
    void scopedPollChecksOwnershipAndRunInOneRuntimeRead() throws Exception {
        started();
        String path = "/api/agent-runs/" + run + "/events?sessionId=";
        response(401, send(anonymous, "GET", path + session, null));
        response(404, send(manager, "GET", path + UUID.randomUUID(), null));
        assertEquals(0, runtimeReads.get());
        var page = response(200, send(manager, "GET", path + session + "&after=0", null));
        assertEquals(run, page.at("/run/id").asText());
        assertEquals(1, runtimeReads.get());
        response(404, send(manager, "GET", path + session + "&attemptId=" + UUID.randomUUID(), null));
        response(404, send(manager, "GET", path.replace(run, UUID.randomUUID().toString()) + session, null));
        response(400, send(manager, "GET", path + session + "&after=100000", null));
    }

    @Test
    void traceAndSessionRoutesUseTheSameOwnerScopedExecution() throws Exception {
        started();
        String traceId = OfficialRunExport.traceId(fixture.actor.principal(), session, run);
        String path = "/api/agent-traces/" + traceId;
        response(401, send(anonymous, "GET", path + "?sessionId=" + session, null));
        response(404, send(manager, "GET", path, null));
        response(404, send(manager, "GET", path + "?sessionId=" + UUID.randomUUID(), null));
        assertEquals(0, runtimeReads.get());
        var located = response(200, send(manager, "GET", path + "?sessionId=" + session, null)).path("run");
        assertEquals(traceId, located.path("traceId").asText());
        assertEquals(located, response(200, send(manager, "GET", path, null)).path("run"));
        assertEquals(located, response(200,
                send(manager, "GET", "/api/agent-sessions/" + session + "/runs", null)).at("/items/0"));
        response(404, send(manager, "GET", "/api/agent-traces/" + "1".repeat(32)
                + "?sessionId=" + session, null));
        response(400, send(manager, "GET", "/api/agent-traces/invalid", null));
    }

    @Test
    void cookieRunAndAttemptDeepLinksRequireObservedFactAndAnonymousIsRejected() throws Exception {
        started();
        add("user.message", Map.of("text", "current turn"));
        add("agent.message", Map.of("run_id", run, "text", "answer"));
        add("session.status_idle", Map.of());
        String runPath = "/api/agent-runs/" + run, attemptPath = "/api/agent-attempts/" + attempt;
        response(401, send(anonymous, "GET", runPath + "?sessionId=" + session, null));
        response(401, send(anonymous, "GET", attemptPath + "?sessionId=" + session, null));
        assertEquals(
                "RUN_LOCATOR_NOT_CAPTURED",
                response(404, send(manager, "GET", runPath, null)).path("error").asText());
        assertEquals(0, runtimeReads.get());
        var first =
                response(200, send(manager, "GET", runPath + "?sessionId=" + session, null))
                        .path("run");
        assertEquals("current turn", first.path("input").asText());
        assertEquals("agentscope-service-java-2.0.4", first.path("engine").asText());
        assertEquals("succeeded", first.path("status").asText());
        assertEquals(attempt, first.path("attemptId").asText());
        assertEquals(first, response(200, send(manager, "GET", runPath, null)).path("run"));
        assertEquals(first, response(200, send(manager, "GET", attemptPath, null)).path("run"));
        response(404, send(manager, "GET", runPath + "?attemptId=" + UUID.randomUUID(), null));
        var events = response(200, send(manager, "GET", attemptPath + "/events", null));
        assertEquals("4", events.path("nextCursor").asText());
        assertEquals("agentscope-service-java-2.0.4", events.at("/items/0/sourceId").asText());
        assertEquals(4, events.path("items").size());
        assertTrue(
                response(200, send(manager, "GET", runPath + "/events?after=4", null))
                        .path("items")
                        .isEmpty());
    }

    @Test
    void inputAfterStartDoesNotTruncateRoundAndAnOldInputIsNotReused() throws Exception {
        started();
        add("user.message", Map.of("text", "after-start"));
        add("agent.message", Map.of("text", "complete"));
        add("session.status_idle", Map.of());
        String second = UUID.randomUUID().toString();
        add("session.run_started", Map.of("run_id", second));
        var runs = projection.sessionRuns(fixture.actor, session);
        assertEquals("after-start", runs.get(0).path("input").asText());
        assertEquals("complete", runs.get(0).at("/result/text").asText());
        assertEquals("succeeded", runs.get(0).path("status").asText());
        assertEquals("", runs.get(1).path("input").asText());
        assertEquals("not_captured", runs.get(1).at("/capture/input").asText());
        assertFalse(runs.get(1).has("attemptId"));
        assertEquals("not_captured", runs.get(1).at("/capture/attempt").asText());
        assertEquals(4, LegacyExecutionProjection.forRun(raw, run).size());
    }

    @Test
    void explicitTurnIdentityWinsAndAmbiguousInputsRemainUncaptured() throws Exception {
        add("user.message", Map.of("text", "correct", "turn_id", "controlled-turn"));
        add("user.message", Map.of("text", "other-turn", "turn_id", "different-turn"));
        started();
        assertEquals(
                "correct",
                projection.sessionRuns(fixture.actor, session).get(0).path("input").asText());
        add(
                "user.message",
                Map.of("text", "second matching message", "turn_id", "controlled-turn"));
        assertEquals(
                "not_captured",
                projection
                        .sessionRuns(fixture.actor, session)
                        .get(0)
                        .at("/capture/input")
                        .asText());
    }

    @Test
    void projectsOnlyRealIdentitiesAndToolArgumentReadyIsNotExecutionStart() throws Exception {
        started();
        String instance = UUID.randomUUID().toString(),
                call = UUID.randomUUID().toString(),
                parent = UUID.randomUUID().toString();
        add(
                "agent.tool_use",
                Map.of(
                        "run_id",
                        run,
                        "member_key",
                        "worker",
                        "member_instance_id",
                        instance,
                        "toolCallId",
                        call,
                        "parent_call_id",
                        parent,
                        "toolName",
                        "lookup",
                        "input",
                        Map.of("order", "B")));
        add(
                "agent.tool_result",
                Map.of(
                        "run_id",
                        run,
                        "toolCallId",
                        call,
                        "member_instance_id",
                        instance,
                        "state",
                        "SUCCESS",
                        "output",
                        "found"));
        add(
                "span.model_request_start",
                Map.of("reply_id", UUID.randomUUID().toString(), "run_id", run));
        var output = node(projection.events(fixture.actor, session, run, "0"));
        var ready = output.at("/items/1");
        assertEquals("tool.operation.arguments_ready", ready.path("eventType").asText());
        assertEquals(instance, ready.path("instanceId").asText());
        assertEquals(call, ready.path("spanId").asText());
        assertEquals(parent, ready.path("parentSpanId").asText());
        assertEquals("worker", ready.at("/payload/memberKey").asText());
        assertEquals(call, ready.at("/payload/frameworkEvent/tool_call_id").asText());
        assertEquals("not_captured", ready.at("/payload/capture/executionStart").asText());
        assertFalse(output.at("/items/3").has("spanId"), "reply_id is not a unique model call ID");
        assertEquals("not_captured", output.at("/items/3/payload/capture/parent").asText());
        assertEquals(attempt, output.at("/items/0/payload/attemptId").asText());
    }

    @Test
    void cursorAdvancesAcrossUnrenderableEventsWithoutRepeatingOutput() throws Exception {
        started();
        add("agent.message", Map.of("text", "answer"));
        add("span.model_request_end", Map.of("run_id", run)).remove("createdAt");
        var output = node(projection.events(fixture.actor, session, run, "0"));
        assertEquals(2, output.path("items").size());
        assertEquals("3", output.path("nextCursor").asText());
        var next = node(projection.events(fixture.actor, session, run, "3"));
        assertTrue(next.path("items").isEmpty());
        assertEquals("3", next.path("nextCursor").asText());
    }

    @Test
    void receiptsAreOwnerSpaceScopedAndEvenRehashedForgeryMustMatchOfficialEvidence()
            throws Exception {
        started();
        projection.sessionRuns(fixture.actor, session);
        for (var other :
                List.of(
                        new Accounts.Actor(
                                UUID.randomUUID().toString(),
                                fixture.actor.spaceId(),
                                fixture.actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"),
                        new Accounts.Actor(
                                fixture.actor.userId(),
                                UUID.randomUUID().toString(),
                                fixture.actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"))) {
            int before = runtimeReads.get();
            assertEquals(
                    "RUN_LOCATOR_NOT_CAPTURED",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> projection.locate(other, null, run, null))
                            .getMessage());
            assertEquals(
                    404,
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> projection.locate(other, session, run, null))
                            .status);
            assertEquals(before, runtimeReads.get());
        }
        fixture.db.tx(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT response_json FROM studio_biz_request_view WHERE"
                                            + " request_key=?",
                                    "run:" + run);
                    var forged =
                            (ObjectNode)
                                    ConfigurationStore.JSON.readTree(text(row, "response_json"));
                    forged.put("startEventId", UUID.randomUUID().toString());
                    String body = json(forged);
                    update(
                            c,
                            "UPDATE studio_biz_request_view SET digest=?,response_json=? WHERE"
                                    + " request_key=?",
                            Passwords.digest(body),
                            document(c, body),
                            "run:" + run);
                    return null;
                });
        assertEquals(
                "RUN_LOCATOR_EVIDENCE_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> projection.locate(fixture.actor, null, run, null))
                        .getMessage());
    }

    @Test
    void switchedWorkspaceCookieCannotUsePreviouslyIndexedRunOrSession() throws Exception {
        started();
        response(
                200,
                send(manager, "GET", "/api/agent-runs/" + run + "?sessionId=" + session, null));
        String space = UUID.randomUUID().toString();
        fixture.db.tx(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_org_space_view (id,tenant_id,name,is_default,enabled,created_at) VALUES (?,?,?,FALSE,TRUE,?)",
                            space,
                            fixture.actor.tenantId(),
                            "Another workspace",
                            System.currentTimeMillis());
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view (space_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                            space,
                            fixture.actor.userId());
                    return null;
                });
        response(200, send(manager, "POST", "/api/me/context", Map.of("workspaceId", space)));
        int before = runtimeReads.get();
        response(404, send(manager, "GET", "/api/agent-runs/" + run, null));
        response(
                404,
                send(
                        manager,
                        "GET",
                        "/api/agent-attempts/" + attempt + "?sessionId=" + session,
                        null));
        assertEquals(before, runtimeReads.get());
    }

    @Test
    void conflictingOfficialAttemptAssociationIsExplicitlyAmbiguous() throws Exception {
        started();
        String next = UUID.randomUUID().toString();
        add("session.run_started", Map.of("run_id", next, "attempt_id", attempt));
        projection.sessionRuns(fixture.actor, session);
        assertEquals(
                "RUN_LOCATOR_AMBIGUOUS",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> projection.locate(fixture.actor, null, null, attempt))
                        .getMessage());
        assertEquals(run, projection.locate(fixture.actor, null, run, null).path("id").asText());
    }

    @Test
    void childOutputAndTerminalEventsDoNotReplaceRootResultOrStatus() throws Exception {
        started();
        add("agent.message", Map.of("text", "root answer"));
        add("agent.message", Map.of("text", "legacy child", "source", "child-session"));
        add("agent.child_message", Map.of("text", "new child"));
        add(
                "session.error",
                Map.of("source", "child-session", "error", Map.of("code", "CHILD_FAILURE")));
        add("session.status_idle", Map.of("source", "child-session"));
        var view = projection.sessionRuns(fixture.actor, session).get(0);
        assertEquals("root answer", view.at("/result/text").asText());
        assertEquals("running", view.path("status").asText());
        add("session.status_idle", Map.of());
        assertEquals(
                "succeeded",
                projection.sessionRuns(fixture.actor, session).get(0).path("status").asText());
    }

    @Test
    void actualTimingHasPrecedenceAndRecordedTimeCannotInventDuration() throws Exception {
        started();
        add("session.status_idle", Map.of());
        var missing = projection.sessionRuns(fixture.actor, session).get(0);
        assertFalse(missing.has("durationMs"));
        assertEquals("not_captured", missing.at("/capture/startedAt").asText());
        ((ObjectNode) raw.get(0).path("payload")).put("occurred_at", "2026-11-02T01:00:00Z");
        ((ObjectNode) raw.get(1).path("payload")).put("occurred_at", "2026-11-02T01:00:02.500Z");
        var actual = projection.sessionRuns(fixture.actor, session).get(0);
        assertEquals(2500, actual.path("durationMs").asLong());
        assertEquals("2026-11-02T01:00:00Z", actual.path("startedAt").asText());
        assertEquals(
                "2026-11-02T01:00:00Z",
                node(projection.events(fixture.actor, session, run, "0"))
                        .at("/items/0/occurredAt")
                        .asText());
        assertEquals(
                "INVALID_CURSOR",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> projection.events(fixture.actor, session, run, "999"))
                        .getMessage());
    }

    @Test
    void repeatedObservationUsesBoundedCacheButDeepLinkStillReadsDatabase() throws Exception {
        started();
        var connections = new AtomicInteger();
        var counted =
                (javax.sql.DataSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {javax.sql.DataSource.class},
                                (proxy, method, args) -> {
                                    if (method.getName().equals("getConnection"))
                                        connections.incrementAndGet();
                                    try {
                                        return method.invoke(fixture.db.source, args);
                                    } catch (java.lang.reflect.InvocationTargetException cause) {
                                        throw cause.getCause();
                                    }
                                });
        var index = new DebugRunAssociations(new Jdbc(counted));
        var link = node(Map.of("id", session));
        index.observe(fixture.actor, link, raw);
        assertEquals(3, connections.get(), "run, trace, attempt");
        for (int i = 0; i < 25; i++) index.observe(fixture.actor, link, raw);
        assertEquals(
                3,
                connections.get(),
                "repeat polling performs no database work for confirmed identical facts");
        index.lookup(fixture.actor, "run", run);
        assertEquals(4, connections.get(), "cache is not authorization or deep-link evidence");
        var changed = raw.deepCopy();
        ((ObjectNode) changed.get(0)).put("id", UUID.randomUUID().toString());
        index.observe(fixture.actor, link, changed);
        assertEquals(7, connections.get());
        assertEquals(
                "RUN_LOCATOR_AMBIGUOUS",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> index.lookup(fixture.actor, "run", run))
                        .getMessage());
    }

    @Test
    void concurrentSameFactsPersistOncePerRunAndAttempt() throws Exception {
        started();
        var connections = new AtomicInteger();
        var counted =
                (javax.sql.DataSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {javax.sql.DataSource.class},
                                (proxy, method, args) -> {
                                    if (method.getName().equals("getConnection"))
                                        connections.incrementAndGet();
                                    try {
                                        return method.invoke(fixture.db.source, args);
                                    } catch (java.lang.reflect.InvocationTargetException cause) {
                                        throw cause.getCause();
                                    }
                                });
        var index = new DebugRunAssociations(new Jdbc(counted));
        var link = node(Map.of("id", session));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(12);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 12; i++)
                futures.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    index.observe(fixture.actor, link, raw);
                                    return null;
                                }));
            start.countDown();
            for (var future : futures) future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(
                    3,
                    connections.get(),
                    "concurrent identical facts persist exactly one run, trace and attempt receipt");
            assertEquals(run, index.lookup(fixture.actor, "run", run).path("runId").asText());
            assertEquals(run, index.lookup(fixture.actor, "trace",
                    OfficialRunExport.traceId(fixture.actor.principal(), session, run)).path("runId").asText());
        } finally {
            start.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void aSlowDatabaseConnectionDoesNotHoldAGlobalIndexMonitor() throws Exception {
        String scope =
                Passwords.digest(
                        "debug-locator/1:"
                                + fixture.actor.tenantId()
                                + "/"
                                + fixture.actor.spaceId()
                                + "/"
                                + fixture.actor.userId());
        int blockedStripe = Math.floorMod((scope + ":run:" + run).hashCode(), 128);
        String otherRun;
        do {
            otherRun = UUID.randomUUID().toString();
        } while (blockedStripe == Math.floorMod((scope + ":run:" + otherRun).hashCode(), 128)
                || blockedStripe == Math.floorMod((scope + ":trace:" + OfficialRunExport.traceId(
                        fixture.actor.principal(), session, otherRun)).hashCode(), 128));
        var one =
                node(
                        List.of(
                                Map.of(
                                        "id",
                                        UUID.randomUUID().toString(),
                                        "seq",
                                        "1",
                                        "type",
                                        "session.run_started",
                                        "payload",
                                        Map.of("run_id", run))));
        var two =
                node(
                        List.of(
                                Map.of(
                                        "id",
                                        UUID.randomUUID().toString(),
                                        "seq",
                                        "2",
                                        "type",
                                        "session.run_started",
                                        "payload",
                                        Map.of("run_id", otherRun))));
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var connections = new AtomicInteger();
        var counted =
                (javax.sql.DataSource)
                        java.lang.reflect.Proxy.newProxyInstance(
                                getClass().getClassLoader(),
                                new Class<?>[] {javax.sql.DataSource.class},
                                (proxy, method, args) -> {
                                    if (method.getName().equals("getConnection")
                                            && connections.incrementAndGet() == 1) {
                                        entered.countDown();
                                        if (!release.await(
                                                10, java.util.concurrent.TimeUnit.SECONDS))
                                            throw new java.sql.SQLException(
                                                    "controlled slow connection timed out");
                                    }
                                    try {
                                        return method.invoke(fixture.db.source, args);
                                    } catch (java.lang.reflect.InvocationTargetException cause) {
                                        throw cause.getCause();
                                    }
                                });
        var index = new DebugRunAssociations(new Jdbc(counted));
        var link = node(Map.of("id", session));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var slow =
                    pool.submit(
                            () -> {
                                index.observe(fixture.actor, link, one);
                                return null;
                            });
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var independent =
                    pool.submit(
                            () -> {
                                index.observe(fixture.actor, link, two);
                                return null;
                            });
            independent.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(
                    slow.isDone(),
                    "independent stripe completes while first stripe is waiting for its"
                            + " connection");
            release.countDown();
            slow.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(4, connections.get(), "each independent run also has its own trace");
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
        }
    }
}
