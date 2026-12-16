package io.agentstudio.platform.commons.concurrent;

import static io.agentstudio.platform.commons.concurrent.StudioExecutors.Lane.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.config.PlatformConfiguration;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class StudioExecutorsTest {
    @Test
    void boundedAdmissionIsolationAndShutdown() throws Exception {
        var policy =
                StudioExecutors.from(
                        new PlatformConfiguration(
                                Map.of(
                                        "STUDIO_POOL_MODEL_THREADS",
                                        "1",
                                        "STUDIO_POOL_MODEL_QUEUE",
                                        "1")));
        var models = policy.workers(MODEL);
        var directory = policy.workers(DIRECTORY);
        var started = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var replayed = new AtomicBoolean();
        Future<?> queued;
        try {
            models.execute(
                    () -> {
                        started.countDown();
                        try {
                            new CountDownLatch(1).await();
                        } catch (InterruptedException expected) {
                            interrupted.set(true);
                            Thread.currentThread().interrupt();
                        }
                    });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var expired = models.submit(() -> replayed.set(true));
            assertTrue(expired.cancel(true));
            models.purge();
            assertTrue(models.getQueue().isEmpty());
            queued = models.submit(() -> replayed.set(true));
            assertThrows(
                    RejectedExecutionException.class,
                    () -> models.execute(() -> replayed.set(true)));
            assertEquals(1, policy.rejected(MODEL));
            assertEquals(0, policy.rejected(DIRECTORY));
            assertTrue(
                    directory
                            .submit(() -> Thread.currentThread().getName())
                            .get(3, TimeUnit.SECONDS)
                            .startsWith("studio-directory-"));
        } finally {
            StudioExecutors.stop(models, directory);
        }
        assertTrue(queued.isCancelled());
        assertTrue(interrupted.get());
        assertFalse(replayed.get());
        assertThrows(
                RejectedExecutionException.class, () -> directory.execute(() -> fail("closed")));
    }

    @Test
    void failuresAndCorrelationDoNotLeakBetweenTasks() throws Exception {
        var policy =
                StudioExecutors.from(
                        new PlatformConfiguration(Map.of("STUDIO_POOL_HTTP_THREADS", "1")));
        var requests = policy.workers(HTTP);
        try {
            MDC.put("requestId", "request-1");
            MDC.put("unrelated", "not-for-worker");
            var correlation =
                    requests.submit(
                            () -> {
                                assertNull(MDC.get("unrelated"));
                                MDC.put("unexpected", "in-worker");
                                return MDC.get("requestId");
                            });
            assertEquals(MDC.get("requestId"), correlation.get(3, TimeUnit.SECONDS));
            MDC.clear();
            var failed =
                    requests.submit(
                            () -> {
                                assertNull(MDC.get("unexpected"));
                                assertNull(MDC.get("requestId"));
                                throw new IllegalStateException();
                            });
            var problem =
                    assertThrows(ExecutionException.class, () -> failed.get(3, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, problem.getCause());
            assertEquals(1L, requests.submit(() -> policy.failed(HTTP)).get(3, TimeUnit.SECONDS));
            assertEquals(0L, policy.failed(MODEL));
        } finally {
            MDC.clear();
            StudioExecutors.stop(requests);
        }
    }

    @Test
    void pollTimerCancelAndFailure() throws Exception {
        var policy =
                StudioExecutors.from(
                        new PlatformConfiguration(
                                Map.of(
                                        "STUDIO_POOL_MODEL_POLL_LIMIT",
                                        "12",
                                        "STUDIO_POOL_MODEL_POLL_THREADS",
                                        "1")));
        assertEquals(12, policy.pollLimit());
        var timers = policy.scheduler(MODEL_POLL);
        try {
            var pending =
                    timers.schedule(() -> fail("cancelled job must not run"), 1, TimeUnit.HOURS);
            assertEquals(1, timers.getQueue().size());
            assertTrue(pending.cancel(false));
            assertTrue(timers.getQueue().isEmpty());
            var error =
                    timers.schedule(
                            () -> {
                                throw new IllegalStateException();
                            },
                            0,
                            TimeUnit.MILLISECONDS);
            assertThrows(ExecutionException.class, () -> error.get(3, TimeUnit.SECONDS));
            assertEquals(1L, policy.failed(MODEL_POLL));
        } finally {
            StudioExecutors.stop(timers);
        }
    }

    @Test
    void invalidConfigurationFailsBeforeWorkIsScheduled() {
        for (String key : new String[] {"MODEL_THREADS", "TEST_READ_QUEUE", "MODEL_POLL_LIMIT"}) {
            for (String value : new String[] {"0", "x", "99999", "-1"}) {
                var config = new PlatformConfiguration(Map.of("STUDIO_POOL_" + key, value));
                assertThrows(IllegalArgumentException.class, () -> StudioExecutors.from(config));
            }
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> StudioExecutors.defaults().workers(STREAM_AUTH));
        assertThrows(
                IllegalArgumentException.class, () -> StudioExecutors.defaults().scheduler(HTTP));
    }
}
