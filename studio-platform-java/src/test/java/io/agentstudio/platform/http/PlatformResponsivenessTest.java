package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.models.ModelApi;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.WorkspaceHttpApiTest;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Real loopback requests and the production work queues. No provider or external DB access. */
class PlatformResponsivenessTest {
    private static HttpRequest.Builder request(PlatformServer server, String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(Duration.ofSeconds(8));
    }

    private static void responsive(HttpClient client, PlatformServer server, String path)
            throws Exception {
        var response =
                client.sendAsync(
                        request(server, path).GET().build(),
                        HttpResponse.BodyHandlers.discarding());
        assertEquals(200, response.get(2, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void fourSlowOrdinaryRequestsLeaveAWorkerAvailableForHealth() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var started = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var store =
                new ConfigurationStore(source)
                        .freezeWith(
                                (principal, definition) -> {
                                    started.countDown();
                                    if (!release.await(10, TimeUnit.SECONDS))
                                        throw new TimeoutException();
                                    return definition;
                                });
        var principal = new WorkspacePrincipal("tenant", "workspace", "user");
        var pools =
                StudioExecutors.from(
                        new PlatformConfiguration(Map.of("STUDIO_POOL_HTTP_THREADS", "5")));
        try (var keep = source.getConnection();
                var server =
                        new PlatformServer(
                                "127.0.0.1",
                                0,
                                store,
                                Map.of("controlled", principal),
                                null,
                                null,
                                pools)) {
            ProjectionFixture.install(keep);
            server.start();
            var client = HttpClient.newHttpClient();
            var writes = new ArrayList<CompletableFuture<HttpResponse<Void>>>();
            try {
                for (int i = 0; i < 4; i++) {
                    var create =
                            request(server, "/v2/agents")
                                    .header("Authorization", "Bearer controlled")
                                    .header("Content-Type", "application/json")
                                    .header("Idempotency-Key", "synthetic-" + i)
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    ConfigurationApiTest.DEFINITION))
                                    .build();
                    writes.add(client.sendAsync(create, HttpResponse.BodyHandlers.discarding()));
                }
                assertTrue(started.await(5, TimeUnit.SECONDS));
                responsive(client, server, "/healthz");
            } finally {
                release.countDown();
            }
            for (var write : writes) assertEquals(201, write.get(5, TimeUnit.SECONDS).statusCode());
        }
    }

    @Test
    void fullStreamPoolAndQueueRefuseExtraStreamWithoutBlockingAccountOrHealth() throws Exception {
        var pools =
                StudioExecutors.from(
                        new PlatformConfiguration(
                                Map.of(
                                        "STUDIO_POOL_HTTP_THREADS", "1",
                                        "STUDIO_POOL_STREAM_THREADS", "4",
                                        "STUDIO_POOL_STREAM_QUEUE", "1")));
        var fixture = new WorkspaceHttpApiTest();
        fixture.setup();
        var streams = new ArrayList<InputStream>();
        var db = fixture.fixture.db;
        var accounts = new Accounts(db, true);
        try {
            CompletableFuture<HttpResponse<String>> queued;
            try (var api =
                            new WorkbenchFixture(
                                    accounts,
                                    fixture.fixture.resources,
                                    Set.of(WorkspaceHttpApiTest.ORIGIN),
                                    false);
                    var models = new ModelApi(fixture.fixture.resources, accounts, pools)) {
                fixture.server.close();
                fixture.server =
                        new PlatformServer(
                                "127.0.0.1",
                                0,
                                new ConfigurationStore(db.source),
                                Map.of(),
                                null,
                                api.build(models),
                                pools);
                fixture.server.start();
                var actor = fixture.fixture.owner;
                String run = id();
                String attempt = id();
                db.tx(
                        c -> {
                            update(
                                    c,
                                    "INSERT INTO studio_model_run_view"
                                        + " (id,tenant_id,space_id,user_id,turn_id,side,status,attempt_id,"
                                        + "snapshot_json,output_text,owner_epoch,created_at) VALUES"
                                        + " (?,?,?,?,?,'A','running',?,?,'','controlled',?)",
                                    run,
                                    actor.tenantId(),
                                    actor.spaceId(),
                                    actor.userId(),
                                    id(),
                                    attempt,
                                    document(c, "{}"),
                                    System.currentTimeMillis());
                            update(
                                    c,
                                    "INSERT INTO studio_model_attempt"
                                        + " (run_id,attempt_id,attempt_no) VALUES (?,?,1)",
                                    run,
                                    attempt);
                            return null;
                        });
                var open = request(fixture.server, "/api/runs/" + run + "/events").GET().build();
                var client = fixture.manager;
                for (int i = 0; i < 4; i++) {
                    var response = client.send(open, HttpResponse.BodyHandlers.ofInputStream());
                    streams.add(response.body());
                    assertEquals(200, response.statusCode());
                    assertTrue(
                            response.headers()
                                    .firstValue("Content-Type")
                                    .orElse("")
                                    .startsWith("text/event-stream"));
                }

                // One extra stream queues, the second must receive a deterministic 503.
                var first = client.sendAsync(open, HttpResponse.BodyHandlers.ofString());
                var second = client.sendAsync(open, HttpResponse.BodyHandlers.ofString());
                var refused = first.applyToEither(second, r -> r).get(3, TimeUnit.SECONDS);
                assertEquals(503, refused.statusCode());
                assertTrue(refused.body().contains("PLATFORM_BUSY"));
                assertEquals(1, pools.rejected(StudioExecutors.Lane.STREAM));
                responsive(client, fixture.server, "/healthz");
                responsive(client, fixture.server, "/api/auth/me");
                queued = first.isDone() ? second : first;
                assertFalse(queued.isDone());
            }
            assertEquals(200, queued.get(3, TimeUnit.SECONDS).statusCode());
        } finally {
            fixture.stop();
            for (var stream : streams) stream.close();
        }
    }
}
