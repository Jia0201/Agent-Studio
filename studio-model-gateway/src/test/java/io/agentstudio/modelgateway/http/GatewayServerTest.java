package io.agentstudio.modelgateway.http;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import io.agentstudio.contracts.model.GatewayEndpoint;
import io.agentstudio.contracts.model.ModelGatewayFactory.Listener;
import io.agentstudio.modelgateway.service.GatewayTraffic;
import io.agentstudio.contracts.model.ModelGateway.Policy;
import io.agentstudio.contracts.model.ModelGateway.Totals;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import io.agentstudio.contracts.model.GatewayInterceptor;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GatewayServerTest {
    @Test void retryHintAcceptsNumericAndHttpDateOnlyAndDiscardsAmbiguity() {
        assertEquals("0", GatewayServer.retryDelay(java.util.List.of()));
        assertEquals("2", GatewayServer.retryDelay(java.util.List.of("002")));
        assertEquals("0", GatewayServer.retryDelay(java.util.List.of("Sun, 06 Nov 1994 08:49:37 GMT")));
        assertEquals("none", GatewayServer.retryDelay(java.util.List.of("1", "2")));
        assertEquals("none", GatewayServer.retryDelay(java.util.List.of("unexpected")));
        assertEquals("none", GatewayServer.retryDelay(java.util.List.of("1234567890123456789")));
    }

    private final String key = UUID.randomUUID().toString();
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final okhttp3.OkHttpClient models = new okhttp3.OkHttpClient.Builder()
            .addInterceptor(GatewayInterceptor.SHARED).callTimeout(Duration.ofSeconds(15)).build();
    private String target;
    private final AtomicInteger second = new AtomicInteger();
    private final GatewayTraffic traffic = new GatewayTraffic(new GatewayTraffic.Store() {
        private Totals totals = new Totals(0, 0, 0, 0, 0);
        public Policy load() { return new Policy(0, 2, 1, 5); }
        public synchronized Totals totals() { return totals; }
        public synchronized void add(Totals d) {
            totals = new Totals(totals.calls() + d.calls(), totals.failures() + d.failures(),
                    totals.limited() + d.limited(), totals.tokens() + d.tokens(), totals.reported() + d.reported());
        }
    }, new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        public Instant instant() { return Instant.ofEpochSecond(second.get()); }
    });

    private int send(int port, String url) throws Exception {
        var request = new okhttp3.Request.Builder().url(url).header("x-api-key", "fixture")
                .post(okhttp3.RequestBody.create("{}", okhttp3.MediaType.get("application/json"))).build();
        try (var binding = LoopbackFixture.select(port, key); var response = models.newCall(request).execute()) {
            response.body().bytes();
            return response.code();
        }
    }

    private void denied(URI endpoint, WebSocket.Builder handshake) {
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> handshake.buildAsync(endpoint, new WebSocket.Listener() {}).get(10, TimeUnit.SECONDS));
    }

    @Test
    void defaultsEnforceBothRateWindowsAndConcurrencyWithoutUnlimitedFallback() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new Policy(0, 0, 50, 600, 100));
        assertThrows(IllegalArgumentException.class, () -> new Policy(0, 1000, 50, 600, 0));
        assertThrows(IllegalArgumentException.class, () -> new Policy(0, 1000, 101, 600, 100));
        traffic.settings(LoopbackFixture.change(new Policy(1, 1000, 50, 600, 100)));
        for (int window = 0; window < 10; window++) {
            second.set(window);
            for (int call = 0; call < 100; call++) {
                assertNotNull(traffic.admit());
                traffic.finish(false, 0);
            }
            assertNull(traffic.admit());
        }
        second.set(10);
        assertNull(traffic.admit());
        second.set(60);
        for (int slot = 0; slot < 50; slot++) assertNotNull(traffic.admit());
        assertNull(traffic.admit());
        for (int slot = 0; slot < 50; slot++) traffic.finish(false, 0);
    }

    @Test
    void perSecondLimitSpansModelsAndPolicyChangesWithoutResettingTheMinuteLimit() throws Exception {
        var attempts = new AtomicInteger();
        var vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vendor.createContext("/", x -> {
            try (x) {
                x.getRequestBody().readAllBytes();
                attempts.incrementAndGet();
                x.sendResponseHeaders(200, -1);
            }
        });
        vendor.start();
        target = "http://127.0.0.1:" + vendor.getAddress().getPort() + "/";
        try (var server = new GatewayServer(new Listener(0, 129, 32, 10, 134217728), key, traffic,
                new ProviderTargets(Set.of(target), Set.of()))) {
            traffic.settings(LoopbackFixture.change(new Policy(1, 3, 4, 5, 1)));
            assertEquals(200, send(server.port(), target + "model-a"));
            assertEquals(429, send(server.port(), target + "model-b"));
            traffic.settings(LoopbackFixture.change(new Policy(2, 3, 4, 5, 2)));
            assertEquals(200, send(server.port(), target + "model-b"));
            assertEquals(429, send(server.port(), target + "model-a"));
            second.set(1);
            assertEquals(200, send(server.port(), target + "model-a"));
            assertEquals(429, send(server.port(), target + "model-b"));
            second.set(60);
            assertEquals(200, send(server.port(), target + "model-b"));
            assertEquals(4, attempts.get());
            assertEquals(3, traffic.settings(null).metrics().limited());
            assertEquals(1, traffic.settings(null).metrics().minuteCalls());
        } finally {
            vendor.stop(0);
        }
    }

    @Test
    void authenticatedRelayEnforcesLivePolicyAndCountsActualDownstreamWork() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vendor.createContext("/v1", x -> {
            try (x) {
                var headers = x.getRequestHeaders();
                if (headers.containsKey(GatewayEndpoint.AUTH)
                        || !"fixture".equals(headers.getFirst("x-api-key"))
                        || x.getRequestBody().readAllBytes().length != 2) {
                    x.sendResponseHeaders(400, -1);
                    return;
                }
                int attempt = attempts.incrementAndGet();
                if (attempt == 1) {
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
                }
                if (attempt == 3) {
                    try { Thread.sleep(1600); }
                    catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
                }
                x.getResponseHeaders().set("Content-Type", "application/json");
                x.getResponseHeaders().set("Retry-After", "0");
                byte[] body = (attempt == 2 ? "{}" : "{\"usage\":{\"total_tokens\":13}}").getBytes(StandardCharsets.UTF_8);
                x.sendResponseHeaders(attempt == 2 ? 503 : 200, body.length);
                x.getResponseBody().write(body);
            }
        });
        vendor.start();
        target = "http://127.0.0.1:" + vendor.getAddress().getPort() + "/v1";
        try (var server = new GatewayServer(new Listener(0, 129, 32, 10, 134217728), key, traffic, new ProviderTargets(Set.of(target), Set.of()))) {
            var endpoint = URI.create("ws://127.0.0.1:" + server.port() + GatewayEndpoint.PATH);
            denied(endpoint, client.newWebSocketBuilder());
            denied(endpoint, client.newWebSocketBuilder().header(GatewayEndpoint.AUTH, key).header("Origin", "null"));
            denied(endpoint, client.newWebSocketBuilder().header(GatewayEndpoint.AUTH, key)
                    .header(GatewayEndpoint.AUTH, key));
            assertEquals(400, send(server.port(), target + "other"));
            assertEquals(0, attempts.get());
            var first = CompletableFuture.supplyAsync(() -> {
                try { return send(server.port(), target); }
                catch (Exception e) { throw new java.util.concurrent.CompletionException(e); }
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertEquals(429, send(server.port(), target));
            assertEquals(1, traffic.settings(null).metrics().active());
            release.countDown();
            assertEquals(200, first.get().intValue());
            assertEquals(0, traffic.settings(null).metrics().active());
            assertEquals(1, traffic.settings(null).metrics().calls());
            assertEquals(503, send(server.port(), target));
            assertEquals(429, send(server.port(), target));
            assertEquals(2, attempts.get());
            traffic.settings(LoopbackFixture.change(new Policy(1, 0, 2, 1)));
            assertThrows(java.io.IOException.class, () -> send(server.port(), target));
            var metrics = traffic.settings(null).metrics();
            assertEquals(1, server.connectionCount());
            assertEquals(3, attempts.get());
            assertEquals(3, metrics.calls());
            assertEquals(2, metrics.limited());
            assertEquals(2, metrics.failures());
            assertEquals(13, metrics.tokens());
            assertEquals(1, metrics.reported());
            assertEquals(0, metrics.active());
        } finally {
            release.countDown();
            vendor.stop(0);
        }
    }

    @Test
    void cancelOnlyOneStreamAndReconnectOnlyForANewRequest() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        vendor.setExecutor(pool);
        vendor.createContext("/", x -> {
            try (x) {
                attempts.incrementAndGet();
                if (x.getRequestURI().getPath().equals("/wait")) {
                    entered.countDown();
                    try { release.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
                }
                var bytes = x.getRequestBody().readAllBytes();
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        });
        vendor.start();
        var base = "http://127.0.0.1:" + vendor.getAddress().getPort();
        traffic.settings(LoopbackFixture.change(new Policy(1, 0, 4, 15)));
        try (var server = new GatewayServer(new Listener(0, 129, 32, 10, 134217728), key,
                traffic, new ProviderTargets(Set.of(base), Set.of()));
             var binding = LoopbackFixture.select(server.port(), key)) {
            var slow = models.newCall(new okhttp3.Request.Builder().url(base + "/wait").build());
            var result = CompletableFuture.supplyAsync(() -> {
                try (var selected = LoopbackFixture.select(server.port(), key); var response = slow.execute()) {
                    return response.code();
                } catch (Exception cancelled) { return -1; }
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            byte[] body = new byte[512 * 1024];
            new java.util.Random(1).nextBytes(body);
            var request = new okhttp3.Request.Builder().url(base + "/echo").post(
                    okhttp3.RequestBody.create(body, okhttp3.MediaType.get("application/octet-stream"))).build();
            try (var response = models.newCall(request).execute()) {
                assertArrayEquals(body, response.body().bytes());
            }
            slow.cancel();
            assertEquals(-1, result.get(3, TimeUnit.SECONDS).intValue());
            release.countDown();
            assertEquals(200, send(server.port(), base + "/echo"));
            assertEquals(1, server.connectionCount());
            assertEquals(3, attempts.get());
            GatewayInterceptor.SHARED.close();
            assertEquals(200, send(server.port(), base + "/echo"));
            assertEquals(2, server.connectionCount());
            assertEquals(4, attempts.get());
        } finally {
            release.countDown();
            vendor.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void callerReadTimeoutAppliesToHeadersAndStreamingReadsWithoutBreakingTheLink() throws Exception {
        var vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        vendor.setExecutor(pool);
        vendor.createContext("/", x -> {
            try (x) {
                var path = x.getRequestURI().getPath();
                attempts.incrementAndGet();
                if (path.equals("/body")) {
                    x.sendResponseHeaders(200, 0);
                    x.getResponseBody().write(1);
                    x.getResponseBody().flush();
                }
                if (!path.equals("/ok")) {
                    try { release.await(3, TimeUnit.SECONDS); }
                    catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
                }
                if (!path.equals("/body")) x.sendResponseHeaders(200, -1);
            }
        });
        vendor.start();
        var base = "http://127.0.0.1:" + vendor.getAddress().getPort();
        traffic.settings(LoopbackFixture.change(new Policy(1, 0, 4, 10)));
        try (var server = new GatewayServer(new Listener(0, 129, 32, 10, 134217728), key,
                traffic, new ProviderTargets(Set.of(base), Set.of()));
             var binding = LoopbackFixture.select(server.port(), key)) {
            var fast = models.newBuilder().readTimeout(500, TimeUnit.MILLISECONDS).build();
            assertEquals(200, send(server.port(), base + "/ok"));
            try (var response = fast.newCall(new okhttp3.Request.Builder().url(base + "/body").build()).execute()) {
                var input = response.body().byteStream();
                assertEquals(1, input.read());
                assertThrows(java.net.SocketTimeoutException.class, input::read);
            }
            var waiting = fast.newCall(new okhttp3.Request.Builder().url(base + "/headers").build());
            assertThrows(java.net.SocketTimeoutException.class, () -> {
                try (var response = waiting.execute()) { response.body().bytes(); }
            });
            assertEquals(200, send(server.port(), base + "/ok"));
            assertEquals(1, server.connectionCount());
            assertEquals(4, attempts.get());
        } finally {
            release.countDown();
            vendor.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void cancellationWithoutReadingAndServerDisconnectReleaseCallsWithoutReplaying() throws Exception {
        var vendor = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        vendor.setExecutor(pool);
        vendor.createContext("/", x -> {
            try (x) {
                attempts.incrementAndGet();
                if (x.getRequestURI().getPath().equals("/ok")) {
                    x.sendResponseHeaders(200, -1);
                    return;
                }
                x.sendResponseHeaders(200, 0);
                x.getResponseBody().write(42);
                x.getResponseBody().flush();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            }
        });
        vendor.start();
        var base = "http://127.0.0.1:" + vendor.getAddress().getPort();
        traffic.settings(LoopbackFixture.change(new Policy(1, 0, 1, 15)));
        try (var server = new GatewayServer(new Listener(0, 129, 32, 10, 134217728), key,
                traffic, new ProviderTargets(Set.of(base), Set.of()));
             var binding = LoopbackFixture.select(server.port(), key)) {
            var request = new okhttp3.Request.Builder().url(base + "/wait").build();
            var idle = models.newCall(request);
            try (var response = idle.execute()) {
                idle.cancel();
                awaitFailures(1);
                assertThrows(java.io.IOException.class, () -> response.body().bytes());
            }
            try (var response = models.newCall(request).execute()) {
                assertEquals(1, server.connectionCount());
                assertEquals(42, response.body().byteStream().read());
                server.getConnections().forEach(connection -> connection.close(1001));
                assertThrows(java.io.IOException.class, () -> response.body().bytes());
                awaitFailures(2);
            }
            assertEquals(2, attempts.get());
            assertEquals(200, send(server.port(), base + "/ok"));
            assertEquals(2, server.connectionCount());
            assertEquals(3, attempts.get());
        } finally {
            release.countDown();
            vendor.stop(0);
            pool.shutdownNow();
        }
    }

    private void awaitFailures(int count) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (traffic.settings(null).metrics().failures() < count && System.nanoTime() < end) Thread.sleep(10);
        assertEquals(count, traffic.settings(null).metrics().failures());
        assertEquals(0, traffic.settings(null).metrics().active());
    }

    @Test
    void evenApprovedProvidersRequireTlsOffLoopback() {
        var targets = new ProviderTargets(Set.of("http://vendor.example/v1", "http://127.0.0.1:18001/v1"), Set.of());
        assertThrows(IllegalArgumentException.class,
                () -> targets.validate("http://vendor.example/v1/chat", "POST"));
        assertNotNull(targets.validate("http://127.0.0.1:18001/v1/chat", "POST"));
    }

    @Test
    void anApprovedNetworkBaseDoesNotOverrideTheProductionOriginRestriction() {
        var targets = new ProviderTargets(Set.of("https://vendor.example/v1"), Set.of("https://other.example"));
        assertThrows(IllegalArgumentException.class,
                () -> targets.validate("https://vendor.example/v1/chat", "POST"));
        assertFalse(targets.allowedOrigin(targets.validate("https://cdn.example/file", "GET")));
        assertTrue(targets.allowedOrigin(targets.validate("https://other.example/v1/models", "GET")));
    }

    @Test
    void multipleDataLinesAndSplitCrLfStayInOneEvent() {
        var meter = new UsageMeter("text/event-stream");
        String text = "data: {\"usage\":\r\ndata: {\"total_tokens\":19}}\r\n\r\ndata: [DONE]\r\n\r\n";
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) meter.write(new byte[]{b}, 1);
        assertTrue(meter.complete());
        assertEquals(19, meter.tokens());
        var truncated = new UsageMeter("text/event-stream");
        byte[] incomplete = "data: {\"choices\":[{\"finish_reason\":\"stop\"}]}\n\n"
                .getBytes(StandardCharsets.UTF_8);
        truncated.write(incomplete, incomplete.length);
        assertFalse(truncated.complete());
    }

    @Test
    void usageRecognizesGeminiCompletionAndProviderStreamErrors() {
        for (var data : java.util.List.of("event:error", "data: {broken")) {
            var meter = new UsageMeter("text/event-stream");
            byte[] bytes = (data + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            meter.write(bytes, bytes.length);
            assertFalse(meter.complete());
        }
        var meter = new UsageMeter("text/event-stream");
        var data = """
                data: {"candidates":[{"finishReason":"STOP"}],"usageMetadata":{"totalTokenCount":42}}

                """.getBytes(StandardCharsets.UTF_8);
        meter.write(data, data.length);
        assertTrue(meter.complete());
        assertEquals(42, meter.tokens());
    }

    @Test
    void privateLiteralsNeedAnApprovedBaseEvenWhenTheClientSkipsDns() {
        var targets = new ProviderTargets(Set.of("https://127.0.0.1:18001/v1"), Set.of());
        assertThrows(IllegalArgumentException.class,
                () -> targets.validate("https://127.0.0.1:18001/other", "POST"));
        assertThrows(IllegalArgumentException.class,
                () -> targets.validate("https://[::1]/v1", "GET"));
        assertNotNull(targets.validate("https://127.0.0.1:18001/v1/models", "GET"));
    }

    @Test
    void fragmentedStreamsDoNotDoubleCountUsageAndFailOnTruncation() {
        String stream = """
                data: {"message":{"usage":{"input_tokens":25,"output_tokens":1}}}

                data: {"usage":{"output_tokens":4}}

                data: {"type":"message_stop"}

                """;
        var meter = new UsageMeter("text/event-stream; charset=utf-8");
        for (byte b : stream.getBytes(StandardCharsets.UTF_8)) meter.write(new byte[]{b}, 1);
        assertTrue(meter.complete());
        assertEquals(29, meter.tokens());
        var truncated = new UsageMeter("text/event-stream");
        var raw = "data: {\"usage\":{\"total_tokens\":6}}\n".getBytes(StandardCharsets.UTF_8);
        truncated.write(raw, raw.length);
        assertFalse(truncated.complete());
        assertEquals(6, truncated.tokens());
    }
}
