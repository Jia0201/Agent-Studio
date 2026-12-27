package io.agentstudio.knowledge.http;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** The bounded request executor is independent of background index workers. */
public final class KnowledgeServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor;

    public KnowledgeServer(String bind, int port, KnowledgeHttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(bind, port), 128);
        executor =
                new ThreadPoolExecutor(
                        8, 8, 0L, TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(executor);
        server.createContext("/", handler);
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
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
