package io.agentstudio.platform.commons.cache;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class SingleFlightTest {
    @Test
    void completedOrFailedValuesAreNeverRetained() throws Exception {
        var reads = new SingleFlight<String, String>(1);
        assertEquals("a", reads.get("same", 0, () -> "a"));
        assertEquals("b", reads.get("same", 0, () -> "b"));
        assertThrows(IllegalStateException.class,
                () -> reads.get("same", 0, () -> { throw new IllegalStateException(); }));
        assertEquals(0, reads.size());
    }

    @Test
    void pendingCallerIsNotEvictedOrCancelledByFollowerTimeout() throws Exception {
        var cache = new SingleFlight<String, String>(1);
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
                return "ok";
            }));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> cache.get("a", 0, () -> fail("duplicate")));
            assertThrows(RejectedExecutionException.class,
                    () -> cache.get("b", 0, () -> fail("over capacity")));
            release.countDown();
            assertEquals("ok", leader.get(3, TimeUnit.SECONDS));
            assertEquals(0, cache.size());
        } finally {
            release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void encryptedSnapshotsAreBoundToScopeAndKey() throws Exception {
        byte[] scope = "tenant/space/user-a".getBytes(StandardCharsets.UTF_8);
        byte[] other = "tenant/space/user-b".getBytes(StandardCharsets.UTF_8);
        byte[] input = "sample text".getBytes(StandardCharsets.UTF_8);
        var key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        var cipher = new SnapshotCipher(key);
        var snapshot = cipher.seal(scope, input);
        assertFalse(Arrays.equals(snapshot, cipher.seal(scope, input)));
        assertArrayEquals(input, new SnapshotCipher(key).open(scope, snapshot));
        assertThrows(GeneralSecurityException.class, () -> cipher.open(other, snapshot));
        assertThrows(GeneralSecurityException.class, () -> new SnapshotCipher(new byte[32]).open(scope, snapshot));
        snapshot[snapshot.length - 1] ^= 1;
        assertThrows(GeneralSecurityException.class, () -> cipher.open(scope, snapshot));
    }
}
