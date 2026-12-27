package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Actual cookie-authenticated HTTP and H2; runtime events come from a controlled service fixture.
 */
abstract class DebugProjectionFixture {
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
    volatile String lastQuery;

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
                    lastQuery = x.getRequestURI().getQuery();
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
                                + " VALUES (?,?,?,?,?,1,?,?,?,?)",
                            fixture.actor.tenantId(),
                            fixture.actor.spaceId(),
                            fixture.actor.userId(),
                            id,
                            app,
                            ApplicationRuntime.AGENTSCOPE.engine,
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
}
