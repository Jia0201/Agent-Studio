package io.agentstudio.platform.execution;

import static io.agentstudio.platform.execution.LegacyExecutionProjection.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.util.ContentDigests;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.observability.TurnAccess;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Best-effort read-through of complete official and gateway runs. No delivery receipt is a run outcome. */
public final class OfficialRunExport implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OfficialRunExport.class);
    private static final long WINDOW_MS = Duration.ofMinutes(15).toMillis();
    private static final int MAX_ATTEMPTS = 65_536;

    private record Scope(String tenant, String workspace) {}

    private final Map<Scope, String> tokens;
    private final TurnAccess turns;
    private final URI endpoint;
    private final HttpClient client;
    private final ExecutorService workers;
    private final long enabledAt = System.currentTimeMillis();
    private final LinkedHashMap<String, Long> attempted = new LinkedHashMap<>();
    private final Set<String> pendingHistory = ConcurrentHashMap.newKeySet();
    private final AtomicLong failures = new AtomicLong();

    @FunctionalInterface
    interface History {
        JsonNode read(String after) throws Exception;
    }

    private static boolean observedSession(String id) {
        return SessionMode.EXECUTION.scopedId(id) || uuid(id);
    }

    static String traceId(WorkspacePrincipal principal, String sessionId, String runId) {
        return correlationHash(principal.tenantId(), principal.workspaceId(), sessionId, runId)
                .substring(0, 32);
    }

    /** Correlate an authorized management view without requiring telemetry to be enabled. */
    public static void attachTraceId(WorkspacePrincipal principal, ObjectNode run) {
        String sessionId = run.path("sessionId").textValue();
        String runId = run.path("id").textValue();
        if (observedSession(sessionId) && uuid(runId))
            run.put("traceId", traceId(principal, sessionId, runId));
    }

    private static String correlationHash(String tenant, String workspace, String sessionId, String runId) {
        String key = String.join("\n", "studio:observed:v1", tenant, workspace, sessionId, runId);
        return ContentDigests.sha256(key.getBytes(UTF_8));
    }

    public OfficialRunExport(PlatformConfiguration config, StudioExecutors pools) {
        turns = TurnAccess.from(config);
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
        observe(principal, link, events, false);
    }

    boolean turnsEnabled() {
        return turns.enabled();
    }

    void observe(WorkspacePrincipal principal, JsonNode link, JsonNode events, boolean debug) {
        project(principal, link, events, debug && turns.enabled(), null);
    }

    void observeGateway(WorkspacePrincipal principal, JsonNode link, JsonNode transcript, History history) {
        observeGateway(principal, link, transcript, false, history);
    }

    void observeGateway(WorkspacePrincipal principal, JsonNode link, JsonNode transcript,
            boolean debug, History history) {
        Scope scope = new Scope(principal.tenantId(), principal.workspaceId());
        if (!tokens.containsKey(scope) || !transcript.isArray()) return;
        String sessionId = link.path("id").asText();
        if (!observedSession(sessionId)) return;
        var starts = new HashMap<String, Long>();
        for (var event : transcript) {
            if (!root(event)) continue;
            String runId = event.at("/payload/run_id").asText();
            if (!uuid(runId)) continue;
            if ("session.run_started".equals(type(event)) && sequence(event) > 0) {
                starts.put(runId, sequence(event));
            } else if (terminalStatus(event) != null && !"session.status_terminated".equals(type(event))) {
                Long start = starts.remove(runId);
                String endedAt = occurred(event);
                if (start != null && endedAt != null && withinWindow(Instant.parse(endedAt))) {
                    String hash = correlationHash(scope.tenant(), scope.workspace(), sessionId, runId);
                    if (!wasAttempted(hash) && pendingHistory.add(hash)) {
                        // The durable gateway admits user.message immediately BEFORE run_started.
                        boolean preview = debug && turns.enabled();
                        long after = Math.max(0, start - (preview ? 2 : 1));
                        readGatewayWindow(principal, link, Long.toString(after), hash, history, preview);
                    }
                }
            }
        }
    }

    private void readGatewayWindow(WorkspacePrincipal principal, JsonNode link, String after,
            String hash, History history, boolean preview) {
        try {
            workers.execute(() -> {
                try {
                    if (wasAttempted(hash)) return;
                    // The transcript omits deltas. Re-read from the known start in the full log.
                    project(principal, link, history.read(after), preview, hash);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    failed("history-interrupted");
                } catch (Exception unavailable) {
                    failed("history-unavailable");
                } finally {
                    pendingHistory.remove(hash);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            pendingHistory.remove(hash);
            failed("history-capacity");
        }
    }

    private boolean withinWindow(Instant finish) {
        Instant now = Instant.now();
        return !finish.isBefore(Instant.ofEpochMilli(enabledAt))
                && !finish.isBefore(now.minusMillis(WINDOW_MS)) && !finish.isAfter(now);
    }

    private static String terminalStatus(JsonNode event) {
        return switch (type(event)) {
            case "session.status_idle" -> "succeeded";
            case "session.error" -> "failed";
            case "session.interrupted" -> "interrupted".equals(event.at("/payload/status").asText())
                    ? "cancelled" : null;
            case "session.status_terminated" -> "unknown";
            default -> null;
        };
    }

    private void project(WorkspacePrincipal principal, JsonNode link, JsonNode events,
            boolean preview, String requestedHash) {
        try {
            Scope scope = new Scope(principal.tenantId(), principal.workspaceId());
            if (!tokens.containsKey(scope)
                    || !events.isArray()
                    || events.isEmpty()
                    || !observedSession(link.path("id").asText())
                    || !link.path("agentId").asText().matches("[A-Za-z0-9_-]{1,64}")
                    || !link.path("configurationRevision").asText().matches("[1-9][0-9]{0,18}"))
                return;
            String control = link.path("officialSessionId").textValue();
            String runtime = link.path("officialRuntimeSessionId").textValue();
            String engine = link.path("engine").asText();
            SessionMode mode = SessionMode.OFF;
            if (SessionMode.EXECUTION.matches(control, runtime)) mode = SessionMode.EXECUTION;
            else if (SessionMode.REQUIRED.matches(control, runtime)) mode = SessionMode.REQUIRED;
            else if (SessionMode.anyScopedId(control) || SessionMode.anyScopedId(runtime)
                    || !ExecutionLinks.isAgentScopeEngine(engine)) return;
            // Only a bound gateway session may add Pi/ADK. A payload cannot select its engine.
            ApplicationRuntime runner = mode.scoped() ? ApplicationRuntime.byEngine(engine) : null;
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
                    start = seq > 0 && uuid(id) && !ambiguous.contains(id)
                            && matches(event, runner, mode, id) ? event : null;
                    continue;
                }
                if (start == null) continue;
                if (!id.isBlank() && !id.equals(start.at("/payload/run_id").asText())) {
                    start = null;
                    continue;
                }
                String outcome = terminalStatus(event);
                if (outcome == null) continue;
                if (!outcome.equals("unknown")
                        && matches(event, runner, mode, start.at("/payload/run_id").asText()))
                    capture(scope, link, start, event, outcome, mode.scoped(), requestedHash,
                            ordered, preview);
                start = null;
            }
        } catch (RuntimeException unavailable) {
            failed("projection");
        }
    }

    private static boolean matches(JsonNode event, ApplicationRuntime runner, SessionMode mode, String run) {
        if (!mode.scoped()) return true;
        var payload = event.path("payload");
        return runner.id.equals(payload.path("runtime").textValue())
                && runner.engine.equals(payload.path("engine").textValue())
                && mode.matchesIsolation(payload.path("isolation").textValue())
                && run.equals(payload.path("run_id").textValue())
                && run.equals(event.path("runId").textValue())
                && run.equals(event.path("run_id").textValue());
    }

    private void capture(Scope scope, JsonNode link, JsonNode start, JsonNode end, String status,
            boolean gateway, String requestedHash, List<JsonNode> timeline, boolean capturePreview) {
        String from = occurred(start), to = occurred(end);
        if (from == null || to == null) return;
        Instant finishedAt = Instant.parse(to);
        if (!withinWindow(finishedAt)) return;
        long begin = Instant.parse(from).toEpochMilli(), finish = finishedAt.toEpochMilli();
        long now = System.currentTimeMillis();
        // Never backfill old history or retry an unknown request after a service restart.
        if (begin < 0 || finish < begin) return;
        String sessionId = link.path("id").asText(), runId = start.at("/payload/run_id").asText();
        String hash = correlationHash(scope.tenant(), scope.workspace(), sessionId, runId);
        // A control-history page can include later turns. They have their own admission windows.
        if (requestedHash != null && !requestedHash.equals(hash)) return;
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
                        .put("studio.observation_source", gateway ? "gateway_run_window" : "official_run_window")
                        .put("studio.start_sequence", sequence(start))
                        .put("studio.end_sequence", sequence(end))
                        .put("studio.usage_captured", false);
        String attempt = start.at("/payload/attempt_id").asText();
        if (uuid(attempt)) attrs.put("studio.attempt_id", attempt);
        if (link.path("agentName").isTextual()) span.put("agent_name", link.get("agentName").textValue());
        try {
            ObservedCalls.append(body.withArray("spans"), link, start, end, timeline);
        } catch (RuntimeException invalid) {
            failed("call-projection");
        }
        if (capturePreview) {
            try {
                var preview = ObservedTurn.preview(link, timeline, start, end, gateway, status.equals("succeeded"));
                if (!preview.isEmpty()) span.set("turn_preview", preview);
            } catch (RuntimeException unavailable) {
                failed("turn-preview");
            }
        }
        // Only this finite allowlist enters the queue. Never retain the runtime event tree.
        if (requestedHash != null) send(scope, body);
        else try {
            workers.execute(() -> send(scope, body));
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            // The queue rejected this task before any request could be sent.
            synchronized (this) { attempted.remove(hash); }
            failed("send-capacity");
        }
    }

    private synchronized boolean wasAttempted(String hash) {
        return attempted.containsKey(hash);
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
            var builder =
                    HttpRequest.newBuilder(endpoint)
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + tokens.get(scope))
                            .header("X-Studio-Expected-Tenant", scope.tenant())
                            .header("X-Studio-Expected-Workspace", scope.workspace());
            byte[] raw = ConfigurationStore.JSON.writeValueAsBytes(body);
            var span = body.at("/spans/0");
            if (span.has("turn_preview")) {
                try {
                    builder.header("X-Studio-Turn-Signature", turns.signIngest(scope.tenant(), scope.workspace(), raw));
                } catch (Exception unavailable) {
                    // No request has been issued yet. Fall back to metadata, never unsigned content.
                    ((com.fasterxml.jackson.databind.node.ObjectNode) span).remove("turn_preview");
                    raw = ConfigurationStore.JSON.writeValueAsBytes(body);
                    failed("turn-signature");
                }
            }
            var request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(raw)).build();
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
