package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

class AgentRuntimeApplicationTest {

    @Test
    void bootsWithSpringBootLoadsApplicationYamlAndServesHealth(@TempDir Path tempDir)
            throws Exception {
        String runtimeToken = UUID.randomUUID().toString();
        String internalToken = UUID.randomUUID().toString();
        var app = AgentRuntimeApplication.application();
        app.addInitializers(
                context ->
                        context.getEnvironment()
                                .getPropertySources()
                                .addFirst(
                                        new MapPropertySource(
                                                "testOverrides",
                                                Map.of(
                                                        "STUDIO_ENV", "test",
                                                        "STUDIO_SESSION_SANDBOX_MODE", "off",
                                                        "STUDIO_PI_SESSION_DIR", tempDir.toString(),
                                                        "STUDIO_AGENT_RUNTIME_HOST", "127.0.0.1",
                                                        "STUDIO_AGENT_RUNTIME_PORT", "0",
                                                        "STUDIO_AGENT_ENABLED_RUNTIMES",
                                                                "pi,google-adk",
                                                        "STUDIO_AGENT_RUNTIME", "pi",
                                                        "STUDIO_AGENT_RUNTIME_TOKEN", runtimeToken,
                                                        "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN",
                                                                internalToken))));
        try (ConfigurableApplicationContext context = app.run()) {
            GatewayConfiguration settings = context.getBean(GatewayConfiguration.class);
            RuntimeConfig config = context.getBean(RuntimeConfig.class);
            MultiRuntimeHttpServer server = context.getBean(MultiRuntimeHttpServer.class);

            assertEquals(15, settings.statementTimeoutSeconds());
            assertEquals(1000L, settings.redisInitialBackoffMs());
            assertEquals(30_000L, settings.redisMaxBackoffMs());
            assertEquals("127.0.0.1", config.host());
            assertTrue(server.port() > 0);

            var http = HttpClient.newHttpClient();
            var uri = URI.create("http://127.0.0.1:" + server.port() + "/api/v1/runtimes");
            var response =
                    http.send(
                            HttpRequest.newBuilder(uri)
                                    .header("Authorization", "Bearer " + runtimeToken)
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("pi"));
            assertTrue(response.body().contains("google-adk"));
        }
    }
}
