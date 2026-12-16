package io.agentstudio.observability.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-dependency JDK 17 async bounded-queue structured span emitter for studio-observability.
 *
 * <p>Design guarantees (aligned with OpenAI Agents SDK &amp; OpenTelemetry BatchSpanProcessor):
 * <ul>
 *   <li>Direct in-process structured JSON push to {@code POST /v1/spans} (no fragile log scraping).</li>
 *   <li>Bounded ring/queue with non-blocking {@code offer()}: never blocks Agent execution threads.</li>
 *   <li>Graceful degradation: telemetry failures are swallowed and never fail model/tool calls.</li>
 * </ul>
 */
public final class OtlpSpanEmitter implements AutoCloseable {
    private final URI endpoint;
    private final String token;
    private final HttpClient http;
    private final ArrayBlockingQueue<String> queue;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicLong failedSpans = new AtomicLong();
    private final Thread worker;

    public OtlpSpanEmitter(String baseUrl, int maxQueueSize) {
        this(baseUrl, maxQueueSize, null);
    }

    private OtlpSpanEmitter(String baseUrl, int maxQueueSize, String token) {
        String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.token = token;
        this.endpoint = URI.create(normalized + "/v1/spans");
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2)).build();
        this.queue = new ArrayBlockingQueue<>(Math.max(64, maxQueueSize));
        this.worker = new Thread(this::flushLoop, "studio-observability-emitter");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    public static OtlpSpanEmitter fromEnv() {
        String token = System.getenv("STUDIO_OBS_INGEST_TOKEN");
        if (token == null || !token.matches("[a-zA-Z0-9._~+/-]+=*")) {
            throw new IllegalArgumentException("Invalid observation ingest token");
        }
        String address = System.getenv().getOrDefault("STUDIO_OBS_URL", System.getenv("STUDIO_OBSERVABILITY_URL"));
        URI origin;
        try {
            origin = URI.create(address);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IllegalArgumentException("Invalid observation origin");
        }
        if (origin.getHost() == null || origin.getRawUserInfo() != null
                || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !Set.of("", "/").contains(origin.getRawPath())
                || !Set.of("http", "https").contains(origin.getScheme())
                || origin.getPort() == 0 || origin.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid observation origin");
        }
        String base = origin.getScheme() + "://" + origin.getRawAuthority();
        if (!Set.of("127.0.0.1", "localhost").contains(origin.getHost())
                && (!"https".equals(origin.getScheme()) || !base.equals(System.getenv("STUDIO_TRUSTED_OBS_ORIGIN")))) {
            throw new IllegalArgumentException("Untrusted observation origin");
        }
        return new OtlpSpanEmitter(base, 2048, token);
    }

    public long failedSpans() {
        return failedSpans.get();
    }

    /** Enqueues a pre-serialized span JSON object without blocking the caller. */
    public boolean emitSpanJson(String spanJsonObject) {
        if (!running.get() || spanJsonObject == null || spanJsonObject.isBlank()) {
            return false;
        }
        return queue.offer(spanJsonObject);
    }

    private void flushLoop() {
        List<String> batch = new ArrayList<>(64);
        while (running.get() || !queue.isEmpty()) {
            try {
                String first = queue.poll(500, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.clear();
                batch.add(first);
                queue.drainTo(batch, 63);
                sendBatch(batch);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {
                // Graceful degradation: telemetry must never disrupt agent execution.
            }
        }
    }

    private void sendBatch(List<String> batch) {
        String payload = "{\"spans\":[" + String.join(",", batch) + "]}";
        HttpRequest.Builder request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(Duration.ofSeconds(3))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        if (token != null) request.header("Authorization", "Bearer " + token);
        try {
            int status = http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status < 200 || status >= 300) failedSpans.addAndGet(batch.size());
        } catch (InterruptedException interrupted) {
            failedSpans.addAndGet(batch.size());
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Drop on transient collector outage instead of piling up memory.
            failedSpans.addAndGet(batch.size());
        }
    }

    @Override
    public void close() {
        if (!running.getAndSet(false)) return;
        try {
            worker.join(3500);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (worker.isAlive()) {
                worker.interrupt();
                int remaining = 0;
                while (queue.poll() != null) remaining++;
                failedSpans.addAndGet(remaining);
            }
        }
    }
}
