package io.agentstudio.platform.execution;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class OfficialRunExportTest {
    private static final WorkspacePrincipal OWNER =
            new WorkspacePrincipal("tenant", "space", "owner");
    private static final String TOKEN = "controlled-observation-transport-key";
    @TempDir Path dir;

    static PlatformConfiguration config(Path dir, int port, WorkspacePrincipal principal)
            throws Exception {
        var key =
                Map.of(
                        "tenantId",
                        principal.tenantId(),
                        "workspaceId",
                        principal.workspaceId(),
                        "token",
                        TOKEN);
        Path file = dir.resolve("test-bindings.json");
        ConfigurationStore.JSON.writeValue(file.toFile(), List.of(key));
        return new PlatformConfiguration(
                Map.of(
                        "STUDIO_OBS_URL",
                        "http://127.0.0.1:" + port,
                        "STUDIO_OBS_INGEST_FILE",
                        file.toString(),
                        "STUDIO_POOL_OBSERVABILITY_THREADS",
                        "1"));
    }

    private static ArrayNode events(String run, String terminal) {
        var events = ConfigurationStore.JSON.createArrayNode();
        long end = System.currentTimeMillis();
        events.addObject()
                .put("type", "session.run_started")
                .put("seq", "1")
                .putObject("payload")
                .put("run_id", run)
                .put("occurred_at", end - 218);
        events.addObject()
                .put("type", "agent.message")
                .put("seq", "2")
                .putObject("payload")
                .put("text", "confidential");
        events.addObject()
                .put("type", terminal)
                .put("seq", "3")
                .putObject("payload")
                .put("occurred_at", end)
                .put("run_id", run)
                .put("error", "confidential")
                .put("status", "interrupted");
        return events;
    }

    @Test
    void rejectsAmbiguousCredentials() throws Exception {
        var cfg = config(dir, 1, OWNER);
        Path file = Path.of(cfg.required("STUDIO_OBS_INGEST_FILE"));
        var entries = (ArrayNode) ConfigurationStore.JSON.readTree(file.toFile());
        var duplicate = entries.get(0).deepCopy();
        entries.add(duplicate);
        for (String field : List.of("workspaceId", "token")) {
            var changed = entries.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) changed.get(1))
                    .put(field, TOKEN + "2");
            ConfigurationStore.JSON.writeValue(file.toFile(), changed);
            var error =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> new OfficialRunExport(cfg, StudioExecutors.from(cfg)));
            assertFalse(error.getMessage().contains(TOKEN));
        }
    }

    @Test
    void shutdownDrainsTheLastAcceptedWindow() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<JsonNode>();
        server.createContext(
                "/v1/spans",
                exchange -> {
                    try (exchange) {
                        requests.add(ConfigurationStore.JSON.readTree(exchange.getRequestBody()));
                        exchange.sendResponseHeaders(200, -1);
                    }
                });
        server.start();
        try {
            var cfg = config(dir, server.getAddress().getPort(), OWNER);
            String run = UUID.randomUUID().toString();
            var link =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("id", UUID.randomUUID().toString())
                            .put("engine", "agentscope-service-java-2.0.5")
                            .put("agentId", "agent-1")
                            .put("configurationRevision", "7");
            try (var exporter = new OfficialRunExport(cfg, StudioExecutors.from(cfg))) {
                exporter.observe(OWNER, link, events(run, "session.status_idle"));
            }
            assertEquals(1, requests.size());
            assertEquals(run, requests.remove().at("/spans/0/run_id").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exportsOnlyOwnedUnambiguousTerminalEvidenceAndDoesNotRetryOnFailure() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<JsonNode>();
        server.createContext(
                "/v1/spans",
                x -> {
                    try (x) {
                        var headers = x.getRequestHeaders();
                        if ("POST".equals(x.getRequestMethod())
                                && ("Bearer " + TOKEN).equals(headers.getFirst("Authorization"))
                                && OWNER.tenantId()
                                        .equals(headers.getFirst("X-Studio-Expected-Tenant"))
                                && OWNER.workspaceId()
                                        .equals(headers.getFirst("X-Studio-Expected-Workspace"))) {
                            requests.add(ConfigurationStore.JSON.readTree(x.getRequestBody()));
                        }
                        x.sendResponseHeaders(503, -1);
                    }
                });
        server.start();
        var link =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", UUID.randomUUID().toString())
                        .put("engine", "agentscope-service-java-2.0.5")
                        .put("agentId", "agent-1")
                        .put("configurationRevision", "7");
        var cfg = config(dir, server.getAddress().getPort(), OWNER);
        try (var exporter = new OfficialRunExport(cfg, StudioExecutors.from(cfg))) {
            String excluded = UUID.randomUUID().toString();
            var raw = events(excluded, "session.status_idle");
            exporter.observe(new WorkspacePrincipal("tenant", "other", "owner"), link, raw);
            exporter.observe(new WorkspacePrincipal("other", "space", "owner"), link, raw);
            exporter.observe(OWNER, link.deepCopy().put("engine", "another"), raw);
            exporter.observe(OWNER, link, events(excluded, "session.status_terminated"));
            exporter.observe(OWNER, link, events(excluded, "session.requires_action"));
            var partial = raw.deepCopy();
            partial.remove(1);
            exporter.observe(OWNER, link, partial);
            var duplicate = raw.deepCopy().add(raw.get(0));
            exporter.observe(OWNER, link, duplicate);
            for (var field : List.of("source", "member_instance_id", "run_id")) {
                var child = raw.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode) child.at("/2/payload"))
                        .put(field, "other");
                exporter.observe(OWNER, link, child);
            }
            var missing = raw.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) missing.at("/0/payload"))
                    .remove("occurred_at");
            exporter.observe(OWNER, link, missing);
            for (String terminal :
                    List.of("session.status_idle", "session.error", "session.interrupted")) {
                String run = UUID.randomUUID().toString();
                var current = events(run, terminal);
                exporter.observe(OWNER, link, current);
                JsonNode request = requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(request);
                assertFalse(request.toString().contains("confidential"));
                assertEquals(1, request.path("spans").size());
                var span = request.at("/spans/0");
                assertEquals(run, span.path("run_id").asText());
                assertEquals(
                        218,
                        span.path("end_time_ms").asLong() - span.path("start_time_ms").asLong());
                assertEquals("7", span.at("/attributes/studio.configuration_revision").asText());
                String expected =
                        switch (terminal) {
                            case "session.status_idle" -> "ok";
                            case "session.error" -> "error";
                            default -> "unset";
                        };
                assertEquals(expected, span.path("status").asText());
                for (int n = 0; n < 3; ++n) exporter.observe(OWNER, link, current);
            }
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS));
        } finally {
            server.stop(0);
        }
    }
}
