package io.agentstudio.platform.commons.cache;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Coalesce simultaneous reads only. There is no local cache of completed values. */
public final class SingleFlight<K, V> {
    private final Map<K, CompletableFuture<V>> active = new HashMap<>();
    private final int capacity;

    public SingleFlight(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("positive capacity required");
        this.capacity = capacity;
    }

    public V get(K key, long peerWaitMillis, Supplier<V> loader)
            throws InterruptedException, ExecutionException, TimeoutException {
        Objects.requireNonNull(key);
        Objects.requireNonNull(loader);
        if (peerWaitMillis < 0) throw new IllegalArgumentException("negative wait");
        CompletableFuture<V> future;
        boolean leader;
        synchronized (active) {
            future = active.get(key);
            leader = future == null;
            if (leader) {
                if (active.size() >= capacity)
                    throw new RejectedExecutionException("Too many concurrent reads");
                future = new CompletableFuture<>();
                active.put(key, future);
            }
        }
        if (!leader) return future.get(peerWaitMillis, TimeUnit.MILLISECONDS);
        try {
            V value = Objects.requireNonNull(loader.get());
            synchronized (active) {
                active.remove(key);
                future.complete(value);
            }
            return value;
        } catch (RuntimeException | Error failure) {
            synchronized (active) {
                active.remove(key);
                future.completeExceptionally(failure);
            }
            throw failure;
        }
    }

    public int size() {
        synchronized (active) {
            return active.size();
        }
    }
}
