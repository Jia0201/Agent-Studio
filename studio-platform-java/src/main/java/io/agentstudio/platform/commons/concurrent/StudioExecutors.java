package io.agentstudio.platform.commons.concurrent;

import io.agentstudio.platform.config.PlatformConfiguration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** Immutable pool policy. Each component owns the workers it requests and stops them on close. */
public final class StudioExecutors {
    public enum Lane {
        TRANSPORT(false),
        HTTP(false),
        CHAT_DISPATCH(false),
        STREAM(false),
        MODEL(false),
        KNOWLEDGE(false),
        TEST_SUBMIT(false),
        TEST_READ(false),
        EVALUATION_CASE(false),
        DIRECTORY(false),
        CHALLENGE_CLEANUP(false),
        OBSERVABILITY(false),
        MODEL_POLL(true),
        STREAM_AUTH(true);
        final boolean scheduled;

        Lane(boolean scheduled) {
            this.scheduled = scheduled;
        }
    }

    private record Size(int threads, int queue) {}

    private static final Logger LOG = LoggerFactory.getLogger(StudioExecutors.class);
    private final EnumMap<Lane, Size> sizes = new EnumMap<>(Lane.class);
    private final EnumMap<Lane, LongAdder> rejections = new EnumMap<>(Lane.class);
    private final EnumMap<Lane, LongAdder> failures = new EnumMap<>(Lane.class);
    private final int pollLimit;
    private final int keepAliveSeconds;
    private final int shutdownTimeoutSeconds;

    private StudioExecutors(PlatformConfiguration config) {
        for (Lane lane : Lane.values()) {
            String key = "STUDIO_POOL_" + lane.name();
            int threads = positive(config, key + "_THREADS", 128);
            int queue = lane.scheduled ? 0 : positive(config, key + "_QUEUE", 4096);
            sizes.put(lane, new Size(threads, queue));
            rejections.put(lane, new LongAdder());
            failures.put(lane, new LongAdder());
        }
        pollLimit = positive(config, "STUDIO_POOL_MODEL_POLL_LIMIT", 4096);
        keepAliveSeconds = config.settings().poolKeepAliveSeconds();
        shutdownTimeoutSeconds = config.settings().poolShutdownTimeoutSeconds();
    }

    public static StudioExecutors from(PlatformConfiguration config) {
        return new StudioExecutors(config);
    }

    public static StudioExecutors defaults() {
        return from(new PlatformConfiguration(Map.of()));
    }

    private static int positive(PlatformConfiguration config, String key, int max) {
        String value = config.configured(key);
        try {
            int number = Integer.parseInt(value);
            if (number >= 1 && number <= max) return number;
        } catch (NumberFormatException ignored) {
            // Do not log configuration values.
        }
        throw new IllegalArgumentException("Expected 1.." + max + " for " + key);
    }

    public int pollLimit() {
        return pollLimit;
    }

    public long rejected(Lane lane) {
        return rejections.get(lane).sum();
    }

    public long failed(Lane lane) {
        return failures.get(lane).sum();
    }

    private RejectedExecutionHandler reject(Lane lane) {
        return (task, pool) -> {
            rejections.get(lane).increment();
            long count = rejected(lane);
            if ((count & (count - 1)) == 0)
                LOG.warn(
                        "pool={} rejected={} active={} queued={}",
                        lane,
                        count,
                        pool.getActiveCount(),
                        pool.getQueue().size());
            throw new RejectedExecutionException("Studio executor unavailable: " + lane);
        };
    }

    private static ThreadFactory factory(Lane lane) {
        var sequence = new AtomicInteger();
        String prefix = "studio-" + lane.name().toLowerCase(Locale.ROOT).replace('_', '-') + "-";
        return task -> {
            Thread thread = new Thread(null, task, prefix + sequence.incrementAndGet(), 0, false);
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler(
                    (worker, failure) ->
                            LOG.error("pool={} uncaught={}", lane, failure.getClass().getName()));
            return thread;
        };
    }

    // Only a correlation ID crosses task boundaries. User identity stays in explicit arguments.
    private <T> Callable<T> observe(Lane lane, Callable<T> task) {
        String requestId = MDC.get("requestId");
        return () -> {
            long start = System.nanoTime();
            MDC.clear();
            if (requestId != null) MDC.put("requestId", requestId);
            try {
                T value = task.call();
                LOG.debug("pool={} elapsedMs={}", lane, elapsed(start));
                return value;
            } catch (CancellationException cancelled) {
                LOG.debug("pool={} cancelled elapsedMs={}", lane, elapsed(start));
                throw cancelled;
            } catch (Exception | Error e) {
                failures.get(lane).increment();
                Throwable failure =
                        e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                LOG.error(
                        "pool={} failed={} elapsedMs={} error={}",
                        lane,
                        failed(lane),
                        elapsed(start),
                        failure.getClass().getName());
                throw e;
            } finally {
                MDC.clear();
            }
        };
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private record ObservedTask(Runnable original, Callable<Void> wrapped) implements Runnable {
        @Override
        public void run() {
            try {
                wrapped.call();
            } catch (ExecutionException alreadyAvailableToCaller) {
                // submit() exposes the original result through its Future.
            } catch (CancellationException cancelled) {
                if (!(original instanceof Future<?>)) throw cancelled;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Exception unexpected) {
                throw new IllegalStateException(unexpected);
            }
        }
    }

    private ObservedTask observe(Lane lane, Runnable task) {
        Objects.requireNonNull(task);
        Callable<Void> wrapped =
                observe(
                        lane,
                        () -> {
                            task.run();
                            if (task instanceof Future<?> result && result.isDone()) result.get();
                            return null;
                        });
        return new ObservedTask(task, wrapped);
    }

    public ThreadPoolExecutor workers(Lane lane) {
        Size size = sizes.get(lane);
        if (size.queue == 0) throw new IllegalArgumentException("Expected worker lane");
        var pool =
                new ThreadPoolExecutor(
                        size.threads,
                        size.threads,
                        keepAliveSeconds,
                        TimeUnit.SECONDS,
                        new ArrayBlockingQueue<>(size.queue),
                        factory(lane),
                        reject(lane)) {
                    @Override
                    public void execute(Runnable task) {
                        super.execute(observe(lane, task));
                    }

                    @Override
                    public void purge() {
                        // Directory and test readers cancel pending work when their budget expires.
                        getQueue().removeIf(task -> task instanceof ObservedTask observed
                                && observed.original instanceof Future<?> future
                                && future.isCancelled());
                        super.purge();
                    }
                };
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** Admission is per tracked model job or active stream, with at most one timer each. */
    public ScheduledThreadPoolExecutor scheduler(Lane lane) {
        Size size = sizes.get(lane);
        if (size.queue != 0) throw new IllegalArgumentException("Expected scheduled lane");
        var pool =
                new ScheduledThreadPoolExecutor(size.threads, factory(lane), reject(lane)) {
                    @Override
                    public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
                        return super.schedule(observe(lane, task), delay, unit);
                    }

                    @Override
                    public <V> ScheduledFuture<V> schedule(
                            Callable<V> task, long delay, TimeUnit unit) {
                        return super.schedule(observe(lane, task), delay, unit);
                    }

                    @Override
                    public ScheduledFuture<?> scheduleWithFixedDelay(
                            Runnable task, long delay, long period, TimeUnit unit) {
                        return super.scheduleWithFixedDelay(
                                observe(lane, task), delay, period, unit);
                    }

                    @Override
                    public ScheduledFuture<?> scheduleAtFixedRate(
                            Runnable task, long delay, long period, TimeUnit unit) {
                        return super.scheduleAtFixedRate(observe(lane, task), delay, period, unit);
                    }
                };
        pool.setRemoveOnCancelPolicy(true);
        pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        pool.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        return pool;
    }

    public void close(ExecutorService... pools) {
        stop(shutdownTimeoutSeconds, pools);
    }

    public static void stop(ExecutorService... pools) {
        stop(2, pools);
    }

    private static void stop(int timeoutSeconds, ExecutorService... pools) {
        for (var pool : pools) {
            for (var task : pool.shutdownNow()) {
                Runnable original = task instanceof ObservedTask wrapped ? wrapped.original : task;
                if (original instanceof Future<?> pending) pending.cancel(false);
            }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        for (var pool : pools) {
            try {
                if (!pool.awaitTermination(
                        Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
                    LOG.warn("Studio worker shutdown timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }
}
