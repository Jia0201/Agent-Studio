package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.WorkspaceHttpApiTest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Actual cookie authentication and HTTP relay; upstream is controlled and never executes an Agent.
 */
class PlatformStreamAuthorizationTest {
    @TempDir Path pins;

    @Test
    void logoutClosesIdleEventConnectionWithoutAnotherUpstreamRequest() throws Exception {
        var fixture = new WorkspaceHttpApiTest();
        fixture.setup();
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(
                "/",
                x -> {
                    calls.incrementAndGet();
                    try {
                        x.getResponseHeaders().set("Content-Type", "text/event-stream");
                        x.sendResponseHeaders(200, 0);
                        x.getResponseBody()
                                .write(
                                        ": connected\n\n"
                                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        x.getResponseBody().flush();
                        release.await(25, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        x.close();
                    }
                });
        upstream.start();
        var reading = Executors.newSingleThreadExecutor();
        try {
            var db = fixture.fixture.db;
            var actor = fixture.fixture.owner;
            var store = new ConfigurationStore(db.source);
            var saved =
                    store.save(
                            actor.principal(),
                            null,
                            null,
                            "stream-agent",
                            ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION));
            String session = UUID.randomUUID().toString();
            db.tx(
                    c -> {
                        update(
                                c,
                                "INSERT INTO studio_agent_session_view"
                                    + " (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,"
                                    + "official_session_id,official_runtime_session_id,engine,created_at)"
                                    + " VALUES (?,?,?,?,?,1,?,?,'controlled',?)",
                                actor.tenantId(),
                                actor.spaceId(),
                                actor.userId(),
                                session,
                                saved.path("id").asText(),
                                "official-session",
                                "official-runtime-session",
                                java.time.Instant.now().toString());
                        return null;
                    });
            var scopes = ConfigurationStore.JSON.createArrayNode();
            scopes.addObject()
                    .put("tenantId", actor.tenantId())
                    .put("workspaceId", actor.spaceId())
                    .put("userId", actor.userId())
                    .put("officialTenant", "controlled")
                    .put("officialNamespace", "controlled");
            var links =
                    new ExecutionLinks(
                            db.source,
                            store,
                            CompilerFixture.create(
                                    ConfigurationStore.JSON.createObjectNode(), pins),
                            new OfficialServiceClient(
                                    URI.create(
                                            "http://127.0.0.1:" + upstream.getAddress().getPort()),
                                    "controlled",
                                    scopes));
            fixture.server.close();
            fixture.server =
                    new PlatformServer(
                            0,
                            store,
                            Map.of(),
                            links,
                            new WorkbenchFixture(
                                            new Accounts(db, true),
                                            fixture.fixture.resources,
                                            Set.of(WorkspaceHttpApiTest.ORIGIN),
                                            false)
                                    .build());
            fixture.server.start();
            fixture.base = "http://127.0.0.1:" + fixture.server.port();
            var response =
                    fixture.manager.send(
                            HttpRequest.newBuilder(
                                            URI.create(
                                                    fixture.base
                                                            + "/v2/sessions/"
                                                            + session
                                                            + "/events/stream"))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            var ended =
                    reading.submit(
                            () ->
                                    new String(
                                            response.body().readAllBytes(),
                                            java.nio.charset.StandardCharsets.UTF_8));
            fixture.body(200, fixture.send("POST", "/api/auth/logout", Map.of(), null, null));
            assertEquals(": connected\n\n", ended.get(20, TimeUnit.SECONDS));
            assertEquals(
                    1, calls.get(), "Revocation must not reconnect or send a cancellation/replay");
        } finally {
            release.countDown();
            fixture.stop();
            upstream.stop(0);
            reading.shutdownNow();
        }
    }
}
