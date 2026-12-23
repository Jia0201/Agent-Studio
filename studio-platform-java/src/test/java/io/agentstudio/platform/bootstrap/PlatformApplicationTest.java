package io.agentstudio.platform.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

class PlatformApplicationTest {
    @TempDir Path directory;

    private static StandardEnvironment isolated(Map<String, Object> properties) {
        var env = new StandardEnvironment();
        env.getPropertySources()
                .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("controlled", properties));
        return env;
    }

    @Test
    void importsOnlyTheTwoPlatformOwnedSandboxNodeSettings() {
        var config = new PlatformApplication().platformConfiguration(isolated(Map.of(
                "STUDIO_SNOWFLAKE_NODE", "1",
                "SKILL_SANDBOX_URL", "http://127.0.0.1:8888",
                "SKILL_SANDBOX_AUTH_KEY", UUID.randomUUID().toString(),
                "SKILL_SANDBOX_APPROVED_IMAGES", "node-only")));
        assertEquals("127.0.0.1", config.origins().skillSandbox().getHost());
        assertNotNull(config.value("SKILL_SANDBOX_AUTH_KEY"));
        assertNull(config.value("SKILL_SANDBOX_APPROVED_IMAGES"));
    }

    @Test
    void requiresExplicitNodeBeforeDatabaseAccess() {
        var app = new PlatformApplication();
        assertThrows(IllegalArgumentException.class,
                () -> app.platformConfiguration(isolated(Map.of())));
        assertThrows(IllegalArgumentException.class,
                () -> app.platformConfiguration(isolated(Map.of("STUDIO_SNOWFLAKE_NODE", "0"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bootOwnsOneListenerAndPoolAndTimesRealConfigurationCalls(boolean withAccounts)
            throws Exception {
        int port;
        var loopback = InetAddress.getByName("127.0.0.1");
        try (var socket = new ServerSocket(0, 1, loopback)) {
            port = socket.getLocalPort();
        }
        var principal = directory.resolve("test-principal.json");
        var token = UUID.randomUUID().toString();
        Files.writeString(
                principal,
                ConfigurationStore.JSON.writeValueAsString(
                        java.util.List.of(
                                Map.of(
                                        "token",
                                        token,
                                        "tenantId",
                                        "t",
                                        "workspaceId",
                                        "s",
                                        "userId",
                                        "u"))));
        var account = directory.resolve("controlled-account.json");
        if (withAccounts) {
            var key = new byte[32];
            new java.security.SecureRandom().nextBytes(key);
            Files.writeString(
                    account,
                    ConfigurationStore.JSON.writeValueAsString(
                            Map.of(
                                    "encryptionKey",
                                            java.util.Base64.getEncoder().encodeToString(key),
                                    "origins", java.util.List.of("http://127.0.0.1:5180"))));
        }
        var app = PlatformApplication.application();
        app.setRegisterShutdownHook(false);
        app.setEnvironment(
                isolated(
                        Map.of(
                                "STUDIO_SNOWFLAKE_NODE", "1",
                                "STUDIO_PLATFORM_PORT",
                                String.valueOf(port),
                                "STUDIO_PRINCIPALS_FILE",
                                principal.toString(),
                                "STUDIO_ACCOUNT_CONFIG_FILE",
                                withAccounts ? account.toString() : "",
                                "STUDIO_POOL_MODEL_POLL_LIMIT",
                                "3",
                                "spring.config.location",
                                "optional:classpath:isolated-test.properties")));
        var hikari = new HikariConfig();
        hikari.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        hikari.setMaximumPoolSize(2);
        try (var pool = new HikariDataSource(hikari)) {
            try (var c = pool.getConnection();
                    var st = c.createStatement()) {
                ProjectionFixture.install(c);
                st.execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
            }
            // Substitute only the test database. Bean dependencies, AOP and HTTP use production
            // wiring.
            app.addInitializers(
                    context ->
                            context.addBeanFactoryPostProcessor(
                                    factory -> {
                                        var definition =
                                                (AbstractBeanDefinition)
                                                        factory.getBeanDefinition(
                                                                "platformDataSource");
                                        definition.setInstanceSupplier(() -> pool);
                                        // H2 does not expose MySQL cross-catalog shard metadata.
                                        ((AbstractBeanDefinition) factory.getBeanDefinition("platformSchema"))
                                                .setInstanceSupplier(() -> io.agentstudio.platform.persistence.PlatformSchema.CURRENT);
                                    }));
            try (var context = app.run()) {
                assertEquals(1, context.getBeansOfType(PlatformServer.class).size());
                assertSame(pool, context.getBean(HikariDataSource.class));
                assertEquals(3, context.getBean(StudioExecutors.class).pollLimit());
                assertEquals(withAccounts ? 1 : 0,
                        context.getBeansOfType(io.agentstudio.platform.http.WorkbenchApi.class).size());
                assertEquals(withAccounts ? 1 : 0,
                        context.getBeansOfType(io.agentstudio.platform.models.ModelApi.class).size());
                assertTrue(AopUtils.isAopProxy(context.getBean(ConfigurationStore.class)));
                var timing = context.getBean(BusinessTiming.class);
                var client = HttpClient.newHttpClient();
                assertEquals(200, request(client, port, "/healthz", token));
                assertEquals(
                        withAccounts ? 401 : 503, request(client, port, "/api/auth/me", token));
                assertEquals(200, request(client, port, "/v2/agents", token));
                assertEquals(404, request(client, port, "/v2/agents/absent", token));
                assertEquals(1, timing.completed());
                assertEquals(1, timing.failed());
            }
            assertTrue(pool.isClosed(), "Boot must close the pool");
            try (var reclaimed = new ServerSocket(port, 1, loopback)) {
                assertEquals(port, reclaimed.getLocalPort());
            }
        }
    }

    private static int request(HttpClient client, int port, String path, String token)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + token)
                        .build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
