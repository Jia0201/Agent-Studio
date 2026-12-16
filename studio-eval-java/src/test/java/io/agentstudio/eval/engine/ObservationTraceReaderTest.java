package io.agentstudio.eval.engine;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.http.EvalApiException;
import io.agentstudio.eval.persistence.EvalScope;
import io.agentstudio.eval.security.EvalAccessGuard;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ObservationTraceReaderTest {
    private static final EvalScope HERE = new EvalScope("tenant-a", "workspace-a", "alice");
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String signingKey = UUID.randomUUID().toString();
    private final Map<String, String> settings = new HashMap<>();
    private final AtomicInteger calls = new AtomicInteger();
    private HttpServer service;
    private TelemetryEmitter telemetry;

    @BeforeEach
    void start() throws Exception {
        var seen = ConcurrentHashMap.<String>newKeySet();
        service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        service.createContext("/", x -> {
            calls.incrementAndGet();
            try (x) {
                var h = x.getRequestHeaders();
                String path = x.getRequestURI().getRawPath();
                String nonce = h.getFirst("X-Studio-Nonce");
                String space = h.getFirst("X-Studio-Workspace");
                String timestamp = h.getFirst("X-Studio-Timestamp");
                String message = String.join("\n", "studio-obs-v1", "GET", path, "", HERE.tenantId(),
                        space, HERE.userId(), timestamp, nonce);
                var mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(signingKey.getBytes(UTF_8), "HmacSHA256"));
                if (!"GET".equals(x.getRequestMethod()) || h.containsKey("Authorization")
                        || !path.equals("/v1/traces/" + ID) || !seen.add(UUID.fromString(nonce).toString())
                        || !HERE.tenantId().equals(h.getFirst("X-Studio-Tenant"))
                        || !HERE.userId().equals(h.getFirst("X-Studio-Subject"))
                        || !timestamp.matches("[0-9]{10}")
                        || !HexFormat.of().formatHex(mac.doFinal(message.getBytes(UTF_8)))
                                .equals(h.getFirst("X-Studio-Signature"))) {
                    x.sendResponseHeaders(401, -1);
                    return;
                }
                if ("hidden".equals(space)) {
                    x.sendResponseHeaders(404, -1);
                    return;
                }
                var out = x.getResponseHeaders();
                out.set("Content-Type", "application/json");
                out.set("X-Studio-Tenant", HERE.tenantId());
                out.set("X-Studio-Workspace", space.equals("mismatch") ? "other" : space);
                if (!space.equals("missing")) out.set("X-Studio-Read-Only", "1");
                if (space.equals("duplicate")) out.add("X-Studio-Tenant", "other");
                byte[] response = """
                    {"trace":{"trace_id":"%s","status":"ok","duration_ms":87,"total_tokens":10},
                    "spans":[{"trace_id":"%s","span_id":"abc","tool_name":"lookup","status":"ok"}]}
                    """.formatted(space.equals("wrong-trace") ? "other" : ID,
                            space.equals("wrong-span") ? "other" : ID).getBytes(UTF_8);
                x.sendResponseHeaders(200, response.length);
                x.getResponseBody().write(response);
            } catch (java.security.GeneralSecurityException e) {
                throw new AssertionError(e);
            }
        });
        service.start();
        settings.put("STUDIO_OBSERVABILITY_URL", "http://127.0.0.1:" + service.getAddress().getPort());
        settings.put("STUDIO_OBS_PROXY_SECRET", signingKey);
        settings.put("STUDIO_OBSERVABILITY_TOKEN", UUID.randomUUID().toString());
        settings.put("STUDIO_EVAL_AUTH_TOKEN_SHA256", EvalAccessGuard.sha256Hex(UUID.randomUUID().toString()));
        telemetry = new TelemetryEmitter(new EvalProperties(settings));
    }

    @AfterEach
    void stop() {
        if (service != null) service.stop(0);
    }

    @Test
    void miningAndReplayUseTheAuthenticatedScopeAndIndependentSignedReads() throws Exception {
        var props = new EvalProperties(settings);
        assertFalse(props.emitTelemetry());
        telemetry.emitExperimentTelemetry(HERE, JSON.createObjectNode(), List.of());
        var mined = telemetry.mineCasesFromTraces(HERE, List.of(ID), true, false).get(0);
        assertEquals("lookup", mined.at("/must_call/0").asText());
        var trial = new RunnerEngine(props, telemetry).runTrial(HERE, mined,
                JSON.readTree("{\"runner\":\"trace_replay\"}"), "app", "version", 1);
        assertEquals("lookup", trial.at("/tool_calls/0/name").asText());
        assertEquals(87, trial.path("latency_ms").asInt());
        assertEquals(10, trial.path("total_tokens").asInt());
        assertEquals(2, calls.get());
    }

    @Test
    void mismatchedEvidenceOrMissingTraceCannotProduceAnEvaluationCase() {
        for (String space : List.of("mismatch", "missing", "duplicate", "wrong-trace", "wrong-span", "hidden")) {
            var scope = new EvalScope(HERE.tenantId(), space, HERE.userId());
            var error = assertThrows(EvalApiException.class, () ->
                    telemetry.mineCasesFromTraces(scope, List.of(ID), true, false));
            assertEquals(space.equals("hidden") ? 404 : 502, error.status());
        }
        assertEquals(6, calls.get());
    }

    @Test
    void neverAllowSigningOnAnonymousIngressOrReadingWithAnIngestionToken() {
        assertEquals(400, assertThrows(EvalApiException.class,
                () -> telemetry.fetchTrace(HERE, "../private")).status());
        settings.remove("STUDIO_EVAL_AUTH_TOKEN_SHA256");
        assertThrows(IllegalArgumentException.class, () -> new TelemetryEmitter(new EvalProperties(settings)));
        settings.remove("STUDIO_OBS_PROXY_SECRET");
        var writesOnly = new TelemetryEmitter(new EvalProperties(settings));
        assertEquals(503, assertThrows(EvalApiException.class, () -> writesOnly.fetchTrace(HERE, ID)).status());
        assertEquals(0, calls.get());
    }
}
