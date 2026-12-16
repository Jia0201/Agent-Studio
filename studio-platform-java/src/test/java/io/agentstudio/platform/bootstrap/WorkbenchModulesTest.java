package io.agentstudio.platform.bootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

class WorkbenchModulesTest {
    private static final String ORIGIN = "http://127.0.0.1:5180";

    @Test
    void productionAssemblyEnforcesSessionAndRoutesAcrossDomains() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (var connection = ds.getConnection();
                var statement = connection.createStatement()) {
            ProjectionFixture.install(connection);
            statement.execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
            var db = new Jdbc(ds);
            var accounts = new Accounts(db, true);
            String password = "Controlled-password-2026";
            accounts.bootstrap("19900000001", password, "测试管理员");
            var store = new ConfigurationStore(ds);
            try (var modules =
                            WorkbenchModules.create(
                                    accounts,
                                    new Resources(db, new byte[32], Set.of()),
                                    Set.of(ORIGIN),
                                    false,
                                    store,
                                    null,
                                    null,
                                    null,
                                    null,
                                    new PlatformConfiguration(Map.of()));
                    var server = new PlatformServer(0, store, Map.of(), null, modules.api())) {
                server.start();
                URI api = URI.create("http://127.0.0.1:" + server.port() + "/api/");
                var client =
                        HttpClient.newBuilder()
                                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                                .build();
                var paths =
                        List.of(
                                "deployments",
                                "auth/me",
                                "conversations",
                                "agent-applications",
                                "prompt-templates",
                                "skill-workspaces",
                                "knowledge-bases",
                                "studio/mcp-workspaces",
                                "studio/resource-entry");
                for (String path : paths)
                    assertEquals(401, get(client, api.resolve(path)).statusCode(), path);
                var observations = api.resolve("observability/v1/traces");
                assertEquals(401, get(client, observations).statusCode());
                var captcha =
                        ConfigurationStore.JSON.readTree(
                                get(client, api.resolve("auth/captcha")).body());
                var login =
                        HttpRequest.newBuilder(api.resolve("auth/login/password"))
                                .header("Origin", ORIGIN)
                                .header("X-Studio-Request", "1")
                                .header("Content-Type", "application/json")
                                .POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                Jdbc.json(
                                                        Map.of(
                                                                "phone",
                                                                "19900000001",
                                                                "password",
                                                                password,
                                                                "challengeId",
                                                                captcha.path("challengeId")
                                                                        .asText(),
                                                                "captcha",
                                                                "T3ST"))))
                                .build();
                assertEquals(
                        200,
                        client.send(login, HttpResponse.BodyHandlers.discarding()).statusCode());
                for (String path : paths)
                    assertEquals(200, get(client, api.resolve(path)).statusCode(), path);
                assertEquals(503, get(client, observations).statusCode());
                var noCsrf =
                        HttpRequest.newBuilder(api.resolve("deployments"))
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build();
                assertEquals(
                        403,
                        client.send(noCsrf, HttpResponse.BodyHandlers.discarding()).statusCode());
            }
        }
    }

    private HttpResponse<String> get(HttpClient client, URI uri) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
