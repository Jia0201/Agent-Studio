package io.agentstudio.agent.runtime.support;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class ModelPinDeadlineTest {
    private static final String HASH = "a".repeat(64);

    private static Map<String, String> config(String url, String timeout) {
        return Map.of("STUDIO_PLATFORM_RESOURCE_URL", url,
                "STUDIO_PLATFORM_RESOURCE_TOKEN", UUID.randomUUID().toString(),
                "STUDIO_MODEL_PIN_REQUEST_TIMEOUT_MS", timeout);
    }

    @Test void expiredTurnAndCancelledTurnNeverReachTheBroker() {
        var broker = new ModelPinClient(config("http://127.0.0.1", "1234")::get,
                (request, maximum) -> fail("Unexpected network dispatch"));
        var expired = new SessionCall();
        expired.deadline(System.nanoTime() - 1);
        assertThrows(InterruptedIOException.class, () -> broker.scoped(expired, Long.MAX_VALUE).read(HASH));
        var cancelled = new SessionCall();
        cancelled.cancel();
        assertThrows(InterruptedException.class, () -> broker.scoped(cancelled, Long.MAX_VALUE).credential(HASH));
    }

    @Test void scopedKnowledgeUsesTheSameConfiguredBrokerAndBudget() throws Exception {
        var broker = new ModelPinClient(config("http://127.0.0.1", "1234")::get, (request, maximum) -> {
            assertTrue(request.timeout().orElseThrow().toMillis() <= 1234);
            return "{\"context\":\"scoped\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        });
        var call = new SessionCall();
        broker.scoped(call, Long.MAX_VALUE);
        var client = ModelPinClient.forCall(call, Long.MAX_VALUE);
        assertEquals("scoped", client.knowledge(HASH, HASH, HASH));
        assertThrows(InterruptedIOException.class, () -> ModelPinClient.forCall(call, System.nanoTime() - 1)
                .knowledge(HASH, HASH, HASH));
    }

    @Test void cancellationAfterHeadersDoesNotWaitForTheBody() throws Exception {
        var headers = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                headers.countDown();
                try { release.await(15, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        });
        var call = new SessionCall();
        var broker = new ModelPinClient(config("http://127.0.0.1:" + server.getAddress().getPort(), "60000")::get);
        var request = new FutureTask<>(() -> broker.scoped(call, Long.MAX_VALUE).credential(HASH));
        var worker = new Thread(request);
        server.start();
        try {
            worker.start();
            assertTrue(headers.await(10, TimeUnit.SECONDS));
            call.cancel();
            var error = assertThrows(ExecutionException.class, () -> request.get(5, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, error.getCause());
        } finally {
            release.countDown();
            request.cancel(true);
            server.stop(0);
        }
    }
}
