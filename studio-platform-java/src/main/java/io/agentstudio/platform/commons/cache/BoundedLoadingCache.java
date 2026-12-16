package io.agentstudio.platform.commons.cache;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Local, bounded read-through cache. One caller loads a key outside the lock, peers only wait.
 * Keys must include the complete visibility scope. Never use for authorization or dispatch.
 * Only immutable or detached values should cross this boundary.
 */
public final class BoundedLoadingCache<K, V> {
    public record Loaded<V>(V value, Duration ttl) {
        public Loaded {
            Objects.requireNonNull(value);
            if (ttl.isNegative()) throw new IllegalArgumentException("negative TTL");
        }
    }

    private static final class Entry<V> {
        final CompletableFuture<V> result = new CompletableFuture<>();
        long expiresAt;
    }

    private final LinkedHashMap<K, Entry<V>> entries = new LinkedHashMap<>(16, .75f, true);
    private final LongSupplier clock;
    private final int capacity;

    public BoundedLoadingCache(int capacity) {
        this(capacity, System::nanoTime);
    }

    BoundedLoadingCache(int capacity, LongSupplier clock) {
        if (capacity < 1) throw new IllegalArgumentException("positive capacity required");
        this.capacity = capacity;
        this.clock = Objects.requireNonNull(clock);
    }

    public V get(K key, long peerWaitMillis, Supplier<Loaded<V>> loader)
            throws InterruptedException, ExecutionException, TimeoutException {
        Objects.requireNonNull(key);
        Objects.requireNonNull(loader);
        if (peerWaitMillis < 0) throw new IllegalArgumentException("negative wait");
        Entry<V> entry;
        boolean leader;
        synchronized (this) {
            expire();
            entry = entries.get(key);
            leader = entry == null;
            if (leader) {
                if (entries.size() == capacity) evictCompleted();
                entry = new Entry<>();
                entries.put(key, entry);
            }
        }
        if (!leader) return entry.result.get(peerWaitMillis, TimeUnit.MILLISECONDS);
        try {
            var loaded = loader.get();
            long ttl = loaded.ttl.toNanos();
            synchronized (this) {
                if (ttl == 0) entries.remove(key, entry);
                entry.expiresAt = clock.getAsLong() + ttl;
                entry.result.complete(loaded.value);
            }
            return loaded.value;
        } catch (RuntimeException | Error error) {
            synchronized (this) {
                entries.remove(key, entry);
                entry.result.completeExceptionally(error);
            }
            throw error;
        }
    }

    private void expire() {
        long now = clock.getAsLong();
        entries.values().removeIf(e -> e.result.isDone() && now - e.expiresAt >= 0);
    }

    private void evictCompleted() {
        var iterator = entries.values().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().result.isDone()) {
                iterator.remove();
                return;
            }
        }
        throw new RejectedExecutionException("cache capacity occupied by pending reads");
    }

    public synchronized void invalidate(K key) {
        entries.remove(key);
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        expire();
        return entries.size();
    }
}
