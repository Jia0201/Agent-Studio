package io.agentstudio.platform.persistence;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.*;
import java.util.Map;

public class ConfigurationApiTest {
    static final ObjectMapper JSON = new ObjectMapper();
    public static final String DEFINITION =
            """
{"schemaVersion":"agent-definition/1","name":"客服","entryMemberKey":"main",
 "members":[{"key":"main","name":"客服","model":null,"systemPrompt":"","parameters":{"temperature":0},"skills":[],"mcpBindings":[],"allowTargets":[]}],
 "limits":{"maxIterations":4,"timeoutMs":10000}}
""";

    @Test
    void savesThroughHttpAndPreservesRevisionAcrossRestartAndScopeIsolation() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = ds.getConnection()) {
                ProjectionFixture.install(connection);
        }
        var principals =
                Map.of(
                        "test-a",
                        new WorkspacePrincipal("tenant-a", "space-a", "user-a"),
                        "same-space-other",
                        new WorkspacePrincipal("tenant-a", "space-a", "other-user"),
                        "test-b",
                        new WorkspacePrincipal("tenant-b", "space-b", "user-b"));
        String id;
        try (var server = new PlatformServer(0, new ConfigurationStore(ds), principals)) {
            server.start();
            var response = send(server, "POST", "/v2/agents", "test-a", DEFINITION, "create-1");
            assertEquals(201, response.statusCode(), response.body());
            id = JSON.readTree(response.body()).path("id").asText();
            assertFalse(id.isBlank());
            assertEquals(
                    response.body(),
                    send(server, "POST", "/v2/agents", "test-a", DEFINITION, "create-1").body());
            assertEquals(
                    409,
                    send(
                                    server,
                                    "POST",
                                    "/v2/agents",
                                    "test-a",
                                    DEFINITION.replace("客服", "changed"),
                                    "create-1")
                            .statusCode());
            assertEquals(
                    200,
                    send(
                                    server,
                                    "PUT",
                                    "/v2/agents/" + id + "?expectedRevision=1",
                                    "test-a",
                                    DEFINITION.replace("客服", "新版"),
                                    "save-2")
                            .statusCode());
            assertEquals(
                    409,
                    send(
                                    server,
                                    "PUT",
                                    "/v2/agents/" + id + "?expectedRevision=1",
                                    "test-a",
                                    DEFINITION,
                                    "save-3")
                            .statusCode());
            assertEquals(
                    404,
                    send(server, "GET", "/v2/agents/" + id, "test-b", null, null).statusCode());
            assertEquals(
                    404,
                    send(server, "GET", "/v2/agents/" + id, "same-space-other", null, null)
                            .statusCode());
            assertEquals(
                    404,
                    send(
                                    server,
                                    "GET",
                                    "/v2/agents/" + id + "/revisions/1",
                                    "same-space-other",
                                    null,
                                    null)
                            .statusCode());
            assertEquals(
                    409,
                    send(
                                    server,
                                    "PUT",
                                    "/v2/agents/" + id + "?expectedRevision=2",
                                    "same-space-other",
                                    DEFINITION,
                                    "foreign-save")
                            .statusCode());
            assertFalse(
                    send(server, "GET", "/v2/agents", "same-space-other", null, null)
                            .body()
                            .contains(id));
            assertEquals(
                    401,
                    send(server, "GET", "/v2/agents/" + id, "invalid", null, null).statusCode());
        }
        try (var server = new PlatformServer(0, new ConfigurationStore(ds), principals)) {
            server.start();
            var old =
                    JSON.readTree(
                            send(
                                            server,
                                            "GET",
                                            "/v2/agents/" + id + "/revisions/1",
                                            "test-a",
                                            null,
                                            null)
                                    .body());
            assertEquals("客服", old.path("definition").path("name").asText());
            assertEquals(0, old.at("/definition/members/0/parameters/temperature").asInt(-1));
            assertTrue(old.at("/definition/members/0/model").isNull());
            assertEquals(
                    "2",
                    JSON.readTree(
                                    send(server, "GET", "/v2/agents/" + id, "test-a", null, null)
                                            .body())
                            .path("revision")
                            .asText());
        }
    }

    public static HttpResponse<String> send(
            PlatformServer server,
            String method,
            String path,
            String token,
            String body,
            String key)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json");
        if (key != null) request.header("Idempotency-Key", key);
        return HttpClient.newHttpClient()
                .send(
                        request.method(
                                        method,
                                        body == null
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }
}
