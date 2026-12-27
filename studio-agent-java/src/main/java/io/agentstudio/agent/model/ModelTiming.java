package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** One logical inference, including its retries. SessionCall serializes invocations even when SDK threads change. */
public final class ModelTiming {
    private static final class Pending extends AtomicReference<ModelTiming> {}

    private static Pending pending(SessionCall transport) {
        return transport.attachment(Pending.class, Pending::new, p -> p.set(null));
    }

    static ModelTiming observe(SessionCall transport, long deadline) {
        var policy = ModelRequestPolicy.forCall(transport);
        return observe(transport, deadline, policy.firstResponseMs(), policy.idleMs());
    }

    static ModelTiming observe(SessionCall transport, long deadline, long firstMillis, long idleMillis) {
        var timing = new ModelTiming(deadline, ModelRequestPolicy.forCall(transport), firstMillis, idleMillis);
        pending(transport).set(timing);
        return timing;
    }

    static ModelTiming current(SessionCall transport) {
        var timing = pending(transport).get();
        return timing == null ? observe(transport, transport.deadline()) : timing;
    }

    static long firstDeadline(SessionCall transport, long deadline, long modelTimeoutNanos) {
        var timing = current(transport);
        long first = timing.deadline(Math.min(timing.firstTimeout, modelTimeoutNanos));
        return deadline == 0 ? first : Math.min(deadline, first);
    }

    void stopPreparation(SessionCall transport) {
        pending(transport).compareAndSet(this, null);
        end = System.nanoTime();
    }

    static ModelTiming take(SessionCall transport) {
        var supplied = pending(transport).getAndSet(null);
        if (supplied != null) return supplied;
        var policy = ModelRequestPolicy.forCall(transport);
        return new ModelTiming(0, policy, policy.firstResponseMs(), policy.idleMs());
    }

    final ModelRequestPolicy policy;
    final long start = System.nanoTime();
    private final long turnDeadline;
    final long firstTimeout;
    final long idleTimeout;
    int attempts;
    long backoff;
    long firstByte;
    long firstProgress;
    long maxIdle;
    String failure;
    volatile long end;

    private ModelTiming(long deadline, ModelRequestPolicy policy, long firstMillis, long idleMillis) {
        this.policy = policy;
        turnDeadline = deadline;
        firstTimeout = TimeUnit.MILLISECONDS.toNanos(firstMillis);
        idleTimeout = TimeUnit.MILLISECONDS.toNanos(idleMillis);
    }

    long deadline(long timeoutNanos) {
        return start + (turnDeadline == 0 ? timeoutNanos : Math.min(timeoutNanos, turnDeadline - start));
    }

    public void writeTo(ObjectNode event) {
        if (end == 0) return;
        event.put("model_attempts", attempts)
                .put("model_elapsed_ms", millis(end - start))
                .put("model_max_idle_ms", millis(maxIdle))
                .put("model_backoff_ms", millis(backoff));
        if (firstByte != 0) event.put("model_first_byte_ms", millis(firstByte - start));
        if (firstProgress != 0) event.put("model_first_response_ms", millis(firstProgress - start));
        if (failure != null) event.put("model_failure_code", failure);
    }

    private static long millis(long nanos) { return TimeUnit.NANOSECONDS.toMillis(nanos); }
}
