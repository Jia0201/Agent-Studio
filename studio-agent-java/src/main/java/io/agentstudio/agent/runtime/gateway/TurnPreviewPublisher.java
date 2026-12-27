package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.StreamListener;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Batches incremental assistant text deltas into bounded runtime preview events. */
final class TurnPreviewPublisher implements StreamListener, AutoCloseable {
    private static final long INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private final ScheduledExecutorService timerExecutor;
    private final RuntimeEventSink sink;
    private final String sessionId;
    private final String runId;
    private final String replyId;
    private final String source;
    private final AtomicBoolean cancelled;
    private final Runnable firstPreview;
    private final Supplier<ObjectNode> metadata;
    private final StringBuilder buffer = new StringBuilder();
    private long sent;
    private ScheduledFuture<?> timer;
    private RuntimeException failure;
    private boolean closed;

    TurnPreviewPublisher(
            ScheduledExecutorService timerExecutor,
            RuntimeEventSink sink,
            String sessionId,
            String runId,
            String replyId,
            String source,
            AtomicBoolean cancelled,
            Supplier<ObjectNode> metadata, Runnable firstPreview) {
        this.firstPreview = firstPreview;
        this.timerExecutor = timerExecutor;
        this.sink = sink;
        this.sessionId = sessionId;
        this.runId = runId;
        this.replyId = replyId;
        this.source = source;
        this.cancelled = cancelled;
        this.metadata = metadata;
    }

    @Override
    public synchronized void onTextDelta(String text) {
        if (closed || cancelled.get() || text == null || text.isEmpty()) return;
        if (failure != null) throw failure;
        buffer.append(text);
        long wait = INTERVAL_NANOS - (System.nanoTime() - sent);
        if (!(sink instanceof GatewayPersistence) || sent == 0 || buffer.length() >= 4096 || wait <= 0) {
            flush();
        } else if (timer == null) {
            timer = timerExecutor.schedule(this::publish, wait, TimeUnit.NANOSECONDS);
        }
    }

    private synchronized void publish() {
        timer = null;
        if (closed) return;
        try {
            flush();
        } catch (RuntimeException rejected) {
            failure = rejected;
        }
    }

    synchronized void flush() {
        if (failure != null) throw failure;
        if (buffer.isEmpty() || cancelled.get()) return;
        sink.emit(
                sessionId,
                "agent.output.delta",
                runId,
                replyId,
                source,
                metadata.get()
                        .put("run_id", runId)
                        .put("delta", buffer.toString())
                        .put("reply_id", replyId));
        buffer.setLength(0);
        if (sent == 0) firstPreview.run();
        sent = System.nanoTime();
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (timer != null) timer.cancel(false);
    }
}
