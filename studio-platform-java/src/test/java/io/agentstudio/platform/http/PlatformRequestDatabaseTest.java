package io.agentstudio.platform.http;

import static org.junit.jupiter.api.Assertions.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

class PlatformRequestDatabaseTest {
    @Test
    void accessLogCorrelatesStatementBudgetAndDoesNotReuseThePreviousRequest() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var principal = new WorkspacePrincipal("tenant", "workspace", "private-user");
        var pools =
                StudioExecutors.from(
                        new PlatformConfiguration(Map.of("STUDIO_POOL_HTTP_THREADS", "1")));
        var access = (Logger) LoggerFactory.getLogger("studio.access");
        var previous = access.getLevel();
        var events = new ConcurrentHashMap<String, CompletableFuture<String>>();
        var sink =
                new AppenderBase<ILoggingEvent>() {
                    @Override
                    protected void append(ILoggingEvent event) {
                        var requestId = event.getMDCPropertyMap().get("requestId");
                        if (requestId != null && event.getMessage().startsWith("platform_request "))
                            events.computeIfAbsent(requestId, k -> new CompletableFuture<>())
                                    .complete(event.getFormattedMessage());
                    }
                };
        sink.start();
        access.addAppender(sink);
        access.setLevel(Level.INFO);
        try (var keep = source.getConnection();
                var server =
                        new PlatformServer(
                                "127.0.0.1",
                                0,
                                new ConfigurationStore(source),
                                Map.of("private-token", principal),
                                null,
                                null,
                                pools)) {
            ProjectionFixture.install(keep);
            server.start();
            var client = HttpClient.newHttpClient();
            for (var path : new String[] {"/v2/agents?value=private-query", "/healthz"}) {
                var response =
                        client.send(
                                HttpRequest.newBuilder(
                                                URI.create(
                                                        "http://127.0.0.1:" + server.port() + path))
                                        .header("Authorization", "Bearer private-token")
                                        .timeout(Duration.ofSeconds(5))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.discarding());
                assertEquals(200, response.statusCode());
                String requestId = response.headers().firstValue("X-Request-ID").orElseThrow();
                String fields = events.computeIfAbsent(requestId, k -> new CompletableFuture<>())
                        .get(3, TimeUnit.SECONDS);
                assertTrue(fields.contains("id=" + requestId));
                assertFalse(fields.contains("private-"));
                assertFalse(fields.contains("studio_agent"));
                assertTrue(fields.contains("dbScope=handler"));
                int expected = path.startsWith("/v2") ? 1 : 0;
                assertTrue(fields.contains("dbBorrows=" + expected + " "));
                assertTrue(fields.contains("dbStatements=" + expected + " "));
            }
        } finally {
            access.detachAppender(sink);
            access.setLevel(previous);
            sink.stop();
        }
    }
}
