package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Real WebSocket + HTTP transports with a local, scripted provider. */
class SessionModelReliabilityTest {
    private final AtomicInteger attempts = new AtomicInteger();
    private final SessionCall transport = new SessionCall();
    private final ObjectNode event = new ObjectMapper().createObjectNode();
    private final CountDownLatch release = new CountDownLatch(1);
    private RuntimeModelConfig model;
    private HttpServer provider;

    @BeforeEach void setUp() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1";
        model = new RuntimeModelConfig("fixture", "test", base, UUID.randomUUID().toString(),
                "openai-chat", Duration.ofSeconds(12), null, null, null, Map.of());
    }

    @AfterEach void close() {
        release.countDown();
        provider.stop(0);
    }

    private void serve(com.sun.net.httpserver.HttpHandler handler) {
        provider.createContext("/v1/chat/completions", x -> {
            try (x) {
                x.getRequestBody().readAllBytes();
                attempts.incrementAndGet();
                handler.handle(x);
            }
        });
        provider.start();
    }

    private static void answer(HttpExchange exchange) throws IOException {
        var data = """
                {"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}
                """.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, data.length);
        exchange.getResponseBody().write(data);
    }

    private String invoke(ModelTiming timing) throws Exception {
        try {
            return SessionModelProxy.complete(model, Set.of(model.baseUrl()), List.of(ChatMessage.user("ask")),
                    List.of(), transport, null).text();
        } finally {
            timing.writeTo(event);
        }
    }

    private String invoke() throws Exception {
        return invoke(SessionModelProxy.observe(transport, System.nanoTime() + TimeUnit.SECONDS.toNanos(15)));
    }

    @Test void retryCannotResetTheLogicalFirstResponseBudget() throws Exception {
        var timing = ModelTiming.observe(transport, 0, 50, 100);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Thread.sleep(75);
        var retried = new ModelAttempts.Progress(timing, deadline, null);
        assertTrue(retried.expired(), "Retry and backoff consumed the same first-response deadline");
    }

    @Test void firstResponseLimitAlsoBoundsTheRetryAfterWait() {
        var rejected = new okhttp3.Response.Builder().code(429).message("throttled")
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .request(new okhttp3.Request.Builder().url(model.baseUrl()).build())
                .header(io.agentstudio.contracts.model.GatewayWire.DETAIL, "THROTTLED:2").build();
        ModelRequestPolicy.from(Map.of("STUDIO_MODEL_FIRST_RESPONSE_TIMEOUT_MS", "1900")).bind(transport);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        var timing = SessionModelProxy.observe(transport, deadline);
        timing.attempts = 1;
        assertThrows(ModelFailure.class, () -> ModelAttempts.retryDelay(rejected, timing, deadline));
    }

    @Test void retryConfigurationIsPerTransportAndRespectsProtocolLimits() {
        assertThrows(IllegalArgumentException.class,
                () -> ModelRequestPolicy.from(Map.of("STUDIO_MODEL_MAX_ATTEMPTS", "4")));
        ModelRequestPolicy.from(Map.of("STUDIO_MODEL_MAX_ATTEMPTS", "1")).bind(transport);
        assertEquals(1, ModelRequestPolicy.forCall(transport).maxAttempts());
        assertEquals(3, ModelRequestPolicy.forCall(new SessionCall()).maxAttempts());
    }

    @Test void retriesExplicitProviderThrottleBeforeOutputWithinOneBudget() throws Exception {
        serve(x -> {
            if (attempts.get() == 1) {
                x.getResponseHeaders().set("Retry-After", "0");
                x.sendResponseHeaders(429, -1);
            } else answer(x);
        });
        assertEquals("ok", invoke());
        assertEquals(2, attempts.get());
        assertEquals(2, event.path("model_attempts").asInt());
        assertTrue(event.path("model_backoff_ms").asLong() > 0);
        assertTrue(event.path("model_first_byte_ms").asLong() >= event.path("model_backoff_ms").asLong());
        assertFalse(event.has("model_failure_code"));
    }

    @Test void providerServiceErrorIsNeverReplayedOrEchoed() {
        serve(x -> {
            x.getResponseHeaders().set("Retry-After", "0");
            x.getResponseHeaders().set("X-Studio-Model-Detail", "BUSY");
            x.sendResponseHeaders(503, 0);
            x.getResponseBody().write("untrusted error text".getBytes(StandardCharsets.UTF_8));
        });
        var failure = assertThrows(ModelFailure.class, this::invoke);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_HTTP_503", failure.code());
        assertEquals(failure.code(), event.path("model_failure_code").asText());
        assertNull(failure.getCause());
        assertFalse(event.toString().contains("untrusted"));
        assertEquals(1, attempts.get());
    }

    @Test void repeatedThrottleStopsAfterThreeAttempts() {
        serve(x -> x.sendResponseHeaders(429, -1));
        var failure = assertThrows(ModelFailure.class, this::invoke);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_HTTP_429", failure.code());
        assertEquals(3, attempts.get());
        assertEquals(3, event.path("model_attempts").asInt());
        assertTrue(event.path("model_backoff_ms").asLong() >= 600);
    }

    @Test void providerDelayBeyondBudgetIsNeverShortened() {
        serve(x -> {
            x.getResponseHeaders().set("Retry-After", "30");
            x.sendResponseHeaders(429, -1);
        });
        var failure = assertThrows(ModelFailure.class, this::invoke);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_HTTP_429", failure.code());
        assertEquals(1, attempts.get());
        assertEquals(0, event.path("model_backoff_ms").asLong());
    }

    @Test void retryCannotResetTheTurnDeadline() {
        serve(x -> {
            x.getResponseHeaders().set("Retry-After", "2");
            x.sendResponseHeaders(429, -1);
        });
        var timing = SessionModelProxy.observe(transport, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1400));
        var failure = assertThrows(ModelFailure.class, () -> invoke(timing));
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_HTTP_429", failure.code());
        assertEquals(1, attempts.get());
        assertEquals(0, event.path("model_backoff_ms").asLong());
    }

    private void pause() {
        try { release.await(5, TimeUnit.SECONDS); }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
    }

    private static void stream(HttpExchange x, String chunk) throws IOException {
        x.getResponseHeaders().set("Content-Type", "text/event-stream");
        x.sendResponseHeaders(200, 0);
        x.getResponseBody().write(chunk.getBytes(StandardCharsets.UTF_8));
        x.getResponseBody().flush();
    }

    @Test void idleTimeStartsWithActualProgressAndNoOutputIsReplayed() {
        serve(x -> {
            stream(x, "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n");
            pause();
        });
        var timing = ModelTiming.observe(transport, 0, 3000, 300);
        var failure = assertThrows(ModelFailure.class, () -> invoke(timing));
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_IDLE_TIMEOUT", failure.code());
        assertTrue(event.has("model_first_response_ms"));
        assertTrue(event.path("model_max_idle_ms").asLong() >= 300);
        assertEquals(1, attempts.get());
    }

    @Test void pingIsNotModelProgress() {
        serve(x -> {
            stream(x, ": keepalive\n\n");
            pause();
        });
        var timing = ModelTiming.observe(transport, 0, 900, 200);
        var failure = assertThrows(ModelFailure.class, () -> invoke(timing));
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_FIRST_RESPONSE_TIMEOUT", failure.code());
        assertTrue(event.has("model_first_byte_ms"));
        assertFalse(event.has("model_first_response_ms"));
        assertEquals(1, attempts.get());
    }

    @Test void cancellationDuringBackoffDoesNotReachAnotherAttempt() throws Exception {
        var sent = new CountDownLatch(1);
        serve(x -> {
            x.getResponseHeaders().set("Retry-After", "2");
            x.sendResponseHeaders(429, -1);
            sent.countDown();
        });
        var task = new java.util.concurrent.FutureTask<>(() -> invoke());
        var worker = new Thread(task);
        worker.start();
        try {
            assertTrue(sent.await(4, TimeUnit.SECONDS));
            Thread.sleep(180);
            transport.cancel();
            var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> task.get(1, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertEquals(1, attempts.get());
            assertFalse(event.has("model_failure_code"));
        } finally {
            transport.cancel();
            worker.join(1000);
        }
    }

    @Test void connectionRefusedBeforeUploadUsesBoundedBackoff() {
        provider.start();
        provider.stop(0);
        var failure = assertThrows(ModelFailure.class, this::invoke);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_CONNECTION", failure.code());
        assertEquals(3, event.path("model_attempts").asInt());
        assertTrue(event.path("model_backoff_ms").asLong() >= 600);
        assertEquals(0, attempts.get());
    }

    @Test void noReplayOfUnknownOutcomeAfterRequestWasRead() {
        serve(x -> x.close());
        var failure = assertThrows(ModelFailure.class, this::invoke);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_OUTCOME_UNKNOWN", failure.code());
        assertEquals(1, attempts.get());
    }

    @Test void eofIsNotCompletionOfAnInterruptedChat() {
        serve(x -> stream(x, "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"));
        var failure = assertThrows(ModelFailure.class, this::invoke);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_TRUNCATED", failure.code());
        assertEquals(1, attempts.get());
    }

    @Test void gatewayRejectionBeforeUploadCanRetryWithoutReplay() throws Exception {
        serve(SessionModelReliabilityTest::answer);
        var admitted = new AtomicInteger();
        var gateway = new io.agentstudio.contracts.model.ModelGateway() {
            public Snapshot settings(Commit unused) { throw new UnsupportedOperationException(); }
            public Policy admit() throws IOException {
                if (admitted.incrementAndGet() == 1) throw new IOException();
                return new Policy(0, 0, 1, 10);
            }
            public void finish(boolean failed, long tokens) {}
        };
        try (var binding = io.agentstudio.modelgateway.http.LoopbackFixture.bind(gateway, model.baseUrl())) {
            assertEquals("ok", invoke());
            assertEquals(2, admitted.get());
            assertEquals(2, event.path("model_attempts").asInt());
            assertEquals(1, attempts.get());
        }
    }

    @Test void finishedHttpBodyWithBrokenJsonIsNeverReplayed() {
        serve(x -> {
            x.sendResponseHeaders(200, 0);
            x.getResponseBody().write("{malformed".getBytes(StandardCharsets.UTF_8));
        });
        var failure = assertThrows(ModelFailure.class, this::invoke);
        assertEquals("MODEL_RESPONSE_UNAVAILABLE_JSON", failure.code());
        assertEquals(1, attempts.get());
    }
}
