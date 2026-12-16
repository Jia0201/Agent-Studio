package io.agentstudio.platform.commons.cache;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class BoundedLoadingCacheTest {
    private static BoundedLoadingCache.Loaded<String> value(String text) {
        return new BoundedLoadingCache.Loaded<>(text, Duration.ofMillis(5));
    }

    @Test
    void expiryEvictionIsolationAndFailureAreDeterministic() throws Exception {
        record Scope(String tenant, String space, String user) {}
        var clock = new AtomicLong();
        var cache = new BoundedLoadingCache<Scope, String>(2, clock::get);
        var first = new Scope("t", "s", "u");
        var second = new Scope("t", "s2", "u");
        var third = new Scope("t2", "s", "u");
        assertEquals("a", cache.get(first, 1, () -> value("a")));
        assertEquals("b", cache.get(second, 1, () -> value("b")));
        assertEquals("a", cache.get(first, 1, () -> fail("cache hit")));
        assertEquals("c", cache.get(third, 1, () -> value("c")));
        assertEquals("new", cache.get(second, 1, () -> value("new")));
        assertEquals(2, cache.size());
        clock.set(TimeUnit.MILLISECONDS.toNanos(5));
        assertEquals(0, cache.size());
        assertThrows(IllegalStateException.class,
                () -> cache.get(first, 0, () -> { throw new IllegalStateException(); }));
        assertEquals(0, cache.size());
        cache.get(first, 0, () -> new BoundedLoadingCache.Loaded<>("large", Duration.ZERO));
        assertEquals(0, cache.size());
        cache.get(first, 0, () -> value("x"));
        cache.invalidate(first);
        assertEquals(0, cache.size());
    }

    @Test
    void pendingCallerIsNotEvictedOrCancelledByFollowerTimeout() throws Exception {
        var cache = new BoundedLoadingCache<String, String>(1, () -> 1L);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var callers = Executors.newSingleThreadExecutor();
        try {
            var leader = callers.submit(() -> cache.get("a", 10, () -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new AssertionError(interrupted);
                }
                return value("ok");
            }));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> cache.get("a", 0, () -> fail("duplicate")));
            assertThrows(RejectedExecutionException.class,
                    () -> cache.get("b", 0, () -> fail("over capacity")));
            release.countDown();
            assertEquals("ok", leader.get(3, TimeUnit.SECONDS));
            assertEquals("ok", cache.get("a", 0, () -> fail("lost active entry")));
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void encryptedSnapshotsAreBoundToScopeAndInstance() throws Exception {
        byte[] scope = "tenant/space/user-a".getBytes(StandardCharsets.UTF_8);
        byte[] other = "tenant/space/user-b".getBytes(StandardCharsets.UTF_8);
        byte[] input = "sample text".getBytes(StandardCharsets.UTF_8);
        var cipher = new SnapshotCipher();
        var snapshot = cipher.seal(scope, input);
        assertFalse(Arrays.equals(snapshot, cipher.seal(scope, input)));
        assertArrayEquals(input, cipher.open(scope, snapshot));
        assertThrows(GeneralSecurityException.class, () -> cipher.open(other, snapshot));
        assertThrows(GeneralSecurityException.class, () -> new SnapshotCipher().open(scope, snapshot));
        snapshot[snapshot.length - 1] ^= 1;
        assertThrows(GeneralSecurityException.class, () -> cipher.open(scope, snapshot));
    }
}
