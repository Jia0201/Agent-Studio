package io.agentstudio.platform.execution;

import static io.agentstudio.platform.execution.LegacyExecutionProjection.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Best-effort read-through of complete official runs. No delivery receipt is a run outcome. */
public final class OfficialRunExport implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OfficialRunExport.class);
    private static final long WINDOW_MS = Duration.ofMinutes(15).toMillis();
    private static final int MAX_ATTEMPTS = 65_536;

    private record Scope(String tenant, String workspace) {}

    private final Map<Scope, String> tokens;
    private final URI endpoint;
    private final HttpClient client;
    private final ExecutorService workers;
    private final long enabledAt = System.currentTimeMillis();
    private final LinkedHashMap<String, Long> attempted = new LinkedHashMap<>();
    private final AtomicLong failures = new AtomicLong();

    public OfficialRunExport(PlatformConfiguration config, StudioExecutors pools) {
        try {
            endpoint =
                    config.origins()
                            .observability(URI.create(config.required("STUDIO_OBS_URL")))
                            .resolve("/v1/spans");
            tokens = bindings(Path.of(config.required("STUDIO_OBS_INGEST_FILE")));
        } catch (Exception invalid) {
            // Jackson and URI exceptions can contain secret values or private file paths.
            throw new IllegalArgumentException("Invalid STUDIO_OBS_URL or STUDIO_OBS_INGEST_FILE");
        }
        client =
                HttpClient.newBuilder()
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .connectTimeout(Duration.ofSeconds(2))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
        workers = pools.workers(StudioExecutors.Lane.OBSERVABILITY);
    }

    private static Map<Scope, String> bindings(Path file) throws java.io.IOException {
        if (!Files.isRegularFile(file) || Files.size(file) > 1_048_576)
            throw new IllegalArgumentException();
        JsonNode entries =
                ConfigurationStore.JSON
                        .reader()
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(Files.readAllBytes(file));
        if (entries == null || !entries.isArray() || entries.isEmpty())
            throw new IllegalArgumentException();
        var unique = new HashSet<String>();
        var values = new HashMap<Scope, String>();
        for (var entry : entries) {
            String tenant = entry.path("tenantId").textValue();
            String workspace = entry.path("workspaceId").textValue();
            String token = entry.path("token").textValue();
            if (entry.size() != 3
                    || tenant == null
                    || !tenant.matches("[A-Za-z0-9_-]{1,64}")
                    || workspace == null
                    || !workspace.matches("[A-Za-z0-9_-]{1,64}")
                    || token == null
                    || !token.matches("[A-Za-z0-9._~+/-]{32,512}=*")
                    || !unique.add(token)
                    || values.put(new Scope(tenant, workspace), token) != null)
                throw new IllegalArgumentException();
        }
        return Map.copyOf(values);
    }

    void observe(WorkspacePrincipal principal, JsonNode link, JsonNode events) {
        try {
            Scope scope = new Scope(principal.tenantId(), principal.workspaceId());
            if (!tokens.containsKey(scope)
                    || !events.isArray()
                    || events.isEmpty()
                    || !ExecutionLinks.isAgentScopeEngine(link.path("engine").asText())
                    || !uuid(link.path("id").asText())
                    || !link.path("agentId").asText().matches("[A-Za-z0-9_-]{1,64}")
                    || !link.path("configurationRevision").asText().matches("[1-9][0-9]{0,18}"))
                return;
            // Resolve only an unambiguous start and a contiguous root terminal event.
            var ordered = ordered(events);
            var seen = new HashSet<String>();
            var ambiguous = new HashSet<String>();
            for (var event : ordered) {
                if (root(event) && type(event).equals("session.run_started")) {
                    String id = event.at("/payload/run_id").asText();
                    if (!seen.add(id)) ambiguous.add(id);
                }
            }
            JsonNode start = null;
            long previous = 0;
            for (var event : ordered) {
                long seq = sequence(event);
                if (seq != previous + 1) start = null;
                previous = seq;
                if (!root(event)) continue;
                String id = event.at("/payload/run_id").asText();
                if (type(event).equals("session.run_started")) {
                    start = seq > 0 && uuid(id) && !ambiguous.contains(id) ? event : null;
                    continue;
                }
                if (start == null) continue;
                if (!id.isBlank() && !id.equals(start.at("/payload/run_id").asText())) {
                    start = null;
                    continue;
                }
                String outcome =
                        switch (type(event)) {
                            case "session.status_idle" -> "succeeded";
                            case "session.error" -> "failed";
                            case "session.interrupted" ->
                                    event.at("/payload/status").asText().equals("interrupted")
                                            ? "cancelled"
                                            : null;
                            case "session.status_terminated" -> "unknown";
                            default -> null;
                        };
                if (outcome == null) continue;
                if (!outcome.equals("unknown")) capture(scope, link, start, event, outcome);
                start = null;
            }
        } catch (RuntimeException unavailable) {
            failed("projection");
        }
    }

    private void capture(Scope scope, JsonNode link, JsonNode start, JsonNode end, String status) {
        String from = occurred(start), to = occurred(end);
        if (from == null || to == null) return;
        long begin = Instant.parse(from).toEpochMilli(), finish = Instant.parse(to).toEpochMilli();
        long now = System.currentTimeMillis();
        // Never backfill old history or retry an unknown request after a service restart.
        if (begin < 0
                || finish < begin
                || finish < enabledAt
                || finish < now - WINDOW_MS
                || finish > now) return;
        String sessionId = link.path("id").asText(), runId = start.at("/payload/run_id").asText();
        String key =
                String.join(
                        "\n",
                        "studio:observed:v1",
                        scope.tenant(),
                        scope.workspace(),
                        sessionId,
                        runId);
        String hash = ContentDigests.sha256(key.getBytes(UTF_8));
        if (!claim(hash, now)) return;
        var body = ConfigurationStore.JSON.createObjectNode();
        var span =
                body.putArray("spans")
                        .addObject()
                        .put("trace_id", hash.substring(0, 32))
                        .put("span_id", hash.substring(32, 48))
                        .put("name", "invoke_agent")
                        .put("kind", "agent")
                        .put("operation_name", "invoke_agent")
                        .put("service_name", "studio-agent-java")
                        .put("session_id", sessionId)
                        .put("run_id", runId)
                        .put("agent_id", link.path("agentId").asText())
                        .put("start_time_ms", begin)
                        .put("end_time_ms", finish)
                        .put(
                                "status",
                                switch (status) {
                                    case "succeeded" -> "ok";
                                    case "failed" -> "error";
                                    default -> "unset";
                                });
        var attrs =
                span.putObject("attributes")
                        .put("studio.run_status", status)
                        .put("studio.engine", link.path("engine").asText())
                        .put(
                                "studio.configuration_revision",
                                link.path("configurationRevision").asText())
                        .put("studio.observation_source", "official_run_window")
                        .put("studio.start_sequence", sequence(start))
                        .put("studio.end_sequence", sequence(end))
                        .put("studio.usage_captured", false);
        String attempt = start.at("/payload/attempt_id").asText();
        if (uuid(attempt)) attrs.put("studio.attempt_id", attempt);
        // Only this finite allowlist enters the queue. Never retain the runtime event tree.
        workers.execute(() -> send(scope, body));
    }

    private synchronized boolean claim(String hash, long now) {
        var timestamps = attempted.values().iterator();
        while (timestamps.hasNext() && timestamps.next() < now - WINDOW_MS) timestamps.remove();
        if (attempted.containsKey(hash)) return false;
        if (attempted.size() >= MAX_ATTEMPTS) {
            failed("capacity");
            return false;
        }
        attempted.put(hash, now);
        return true;
    }

    private void send(Scope scope, JsonNode body) {
        try {
            var request =
                    HttpRequest.newBuilder(endpoint)
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + tokens.get(scope))
                            .header("X-Studio-Expected-Tenant", scope.tenant())
                            .header("X-Studio-Expected-Workspace", scope.workspace())
                            .POST(
                                    HttpRequest.BodyPublishers.ofByteArray(
                                            ConfigurationStore.JSON.writeValueAsBytes(body)))
                            .build();
            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) failed("http-" + response.statusCode());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failed("interrupted");
        } catch (Exception unknown) {
            failed("unknown");
        }
    }

    private void failed(String reason) {
        long count = failures.incrementAndGet();
        if ((count & (count - 1)) == 0)
            LOG.warn("observability_export failures={} reason={}", count, reason);
    }

    @Override
    public void close() {
        // A normal service stop can immediately follow the last observed run.
        // Drain accepted work for one request timeout, without re-dispatch.
        workers.shutdown();
        try {
            if (!workers.awaitTermination(6, TimeUnit.SECONDS)) {
                LOG.warn("Observation export did not drain before shutdown");
                StudioExecutors.stop(workers);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            StudioExecutors.stop(workers);
        }
    }
}
