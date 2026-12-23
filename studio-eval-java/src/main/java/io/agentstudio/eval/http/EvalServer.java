package io.agentstudio.eval.http;

import com.sun.net.httpserver.HttpServer;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.config.EvalSettings;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Embedded HTTP transport matching studio-platform-java's PlatformServer lifecycle.
 */
public final class EvalServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor;
    private final EvalSettings.Http http;

    public EvalServer(EvalProperties properties, EvalHttpHandler handler) throws IOException {
        this.http = properties.http();
        var address = new InetSocketAddress(properties.bindAddress(), properties.port());
        this.server = HttpServer.create(address, http.backlog());
        // Backpressure on the dispatcher instead of an unbounded queue of exchanges.
        this.executor = new ThreadPoolExecutor(
                http.threads(), http.threads(), 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(http.queueCapacity()), new ThreadPoolExecutor.CallerRunsPolicy());
        this.server.setExecutor(executor);
        this.server.createContext("/", handler);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(http.stopSeconds());
        executor.shutdown();
        try {
            if (!executor.awaitTermination(http.shutdownSeconds(), TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ignored) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
