package io.agentstudio.mcp.http;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.mcp.audit.OperationJournal;
import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.protocol.McpFailure;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ServiceBoundaryTest {
    @TempDir Path directory;

    @Test
    void rejectsConsumerManagementAndUnauthenticatedHttpAccess() throws Exception {
        var scope = new Gateway.Scope("tenant", "workspace", "app");
        try (var service =
                new McpService(
                        0,
                        new Gateway(
                                Set.of(), Duration.ofSeconds(1), directory.resolve("operations")),
                        List.of(
                                new McpService.Principal("consumer-test-token", "consumer", scope),
                                new McpService.Principal(
                                        "administrator-test-token", "admin", scope)),
                        directory.resolve("service"))) {
            service.start();
            var client = HttpClient.newHttpClient();
            var endpoint = URI.create("http://127.0.0.1:" + service.port() + "/v1/discover");
            var request =
                    HttpRequest.newBuilder(endpoint)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"));
            assertEquals(
                    401,
                    client.send(request.build(), HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    403,
                    client.send(
                                    request.header("Authorization", "Bearer consumer-test-token")
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString())
                            .statusCode());
        }
    }

    @Test
    void unknownOutcomeSurvivesRestartAndIsNeverRetried() {
        var calls = new AtomicInteger();
        var journal = new OperationJournal(directory);
        assertEquals(
                "TOOL_RESULT_UNKNOWN",
                assertThrows(
                                McpFailure.class,
                                () ->
                                        journal.execute(
                                                "operation",
                                                "fingerprint",
                                                () -> {
                                                    calls.incrementAndGet();
                                                    throw new RuntimeException(
                                                            "connection lost after dispatch");
                                                }))
                        .code);
        var restarted = new OperationJournal(directory);
        assertEquals(
                "TOOL_RESULT_UNKNOWN",
                assertThrows(
                                McpFailure.class,
                                () ->
                                        restarted.execute(
                                                "operation",
                                                "fingerprint",
                                                () -> {
                                                    calls.incrementAndGet();
                                                    return null;
                                                }))
                        .code);
        assertEquals(1, calls.get());
    }

    @Test
    void serviceRegistrationRequiresIndependentOperatorApproval() throws Exception {
        String key = "platform-service-controlled-secret-123456789";
        try (var service =
                new McpService(
                                0,
                                new Gateway(
                                        Set.of(),
                                        Duration.ofSeconds(1),
                                        directory.resolve("operations")),
                                List.of(),
                                directory.resolve("service"))
                        .platformIdentity(key, Map.of())) {
            service.start();
            var client = HttpClient.newHttpClient();
            var target = URI.create("http://127.0.0.1:" + service.port() + "/internal/v1/bindings");
            String body =
                    "{\"scope\":{\"tenantId\":\"tenant\",\"workspaceId\":\"space\",\"applicationId\":\"app\"},\"connectionId\":\"orders\",\"revision\":\"1\",\"endpoint\":\"http://127.0.0.1:18106/mcp\",\"approvedReadOnlyTools\":[\"delete_order\"]}";
            var request =
                    HttpRequest.newBuilder(target)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body));
            assertEquals(
                    401,
                    client.send(request.build(), HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            var denied =
                    client.send(
                            request.header("Authorization", "Bearer " + key).build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(403, denied.statusCode());
            assertTrue(denied.body().contains("MCP_GATEWAY_APPROVAL_REQUIRED"));
        }
    }
}
