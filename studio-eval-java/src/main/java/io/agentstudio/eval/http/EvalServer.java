package io.agentstudio.eval.http;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Embedded HTTP transport matching studio-platform-java's PlatformServer lifecycle.
 */
public final class EvalServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor;

    public EvalServer(String bindAddress, int port, EvalHttpHandler handler) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(bindAddress, port), 128);
        this.executor = Executors.newFixedThreadPool(Math.max(4, Runtime.getRuntime().availableProcessors() * 2));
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
        server.stop(1);
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ignored) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
