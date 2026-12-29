package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.contracts.PrivateFiles;
import java.io.*;
import java.nio.file.*;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Transport only. Pi owns its agent loop, session tree, and compaction entries. */
final class PiNativeWorker implements AutoCloseable {
    private static final int MAX_FRAME = 6 << 20;
    private static final int MAX_STATE = 4 << 20;
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
        var thread = new Thread(task,"studio-pi-watchdog");
        thread.setDaemon(true);
        return thread;
    });
    static { TIMER.setRemoveOnCancelPolicy(true); }

    private final Path node, directory;
    @FunctionalInterface
    interface Launcher { Process start(ProcessBuilder command) throws IOException; }
    private final Launcher launcher;
    private final long startupMillis;
    private final ExecutorService refill = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "studio-pi-prewarm");
        thread.setDaemon(true);
        return thread;
    });
    // Guarded by this. Only a process that has never received input can occupy standby.
    private final Set<Process> active = new HashSet<>();
    private Worker standby;
    private boolean replacedIdle;
    private boolean closed;

    // Publish only the latest launch. A normal refill must not make a healthy SDK flap
    // while a previous process is serving a turn. Never retain the worker or its stream.
    private record SdkHealth(boolean previous, CompletableFuture<Boolean> handshake) {
        static final SdkHealth DOWN = new SdkHealth(false, CompletableFuture.completedFuture(false));
        boolean ready() { return handshake.getNow(previous); }
    }
    private volatile SdkHealth health = SdkHealth.DOWN;

    static PiNativeWorker configured(Map<String,String> env) {
        return configured(env, ProcessBuilder::start);
    }

    static PiNativeWorker configured(Map<String,String> env, Launcher launcher) {
        return configured(env, launcher, TimeUnit.SECONDS.toMillis(30));
    }

    static PiNativeWorker configured(Map<String,String> env, Launcher launcher, long startupMillis) {
        String node = env.get("STUDIO_PI_NODE"), root = env.get("STUDIO_PI_SDK_DIR");
        if (node == null && root == null) return null;
        try {
            var executable = Path.of(node);
            var directory = Path.of(root);
            if (!executable.isAbsolute() || !directory.isAbsolute() || !Files.isExecutable(executable)
                    || !Files.isRegularFile(directory.resolve("worker.mjs"))) throw new IOException();
            var installed = directory.resolve("node_modules/@earendil-works/pi-coding-agent/package.json");
            String version = JSON.readTree(installed.toFile()).path("version").textValue();
            if (!RuntimeKind.PI_SDK_VERSION.equals(version)) throw new IOException();
            return new PiNativeWorker(executable.toRealPath(), directory.toRealPath(), launcher, startupMillis);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("PI_SDK_CONFIGURATION_INVALID");
        }
    }

    private PiNativeWorker(Path node, Path directory, Launcher launcher, long startupMillis) {
        this.node = node;
        this.directory = directory;
        this.launcher = launcher;
        this.startupMillis = startupMillis;
    }

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(PiNativeWorker.class);

    boolean isReady() { return health.ready(); }

    // Only an authenticated chat may wait for the startup watchdog or retry a failed
    // prewarm. Concurrent callers share the same handshake and never claim the worker.
    boolean awaitAvailable() throws InterruptedException {
        SdkHealth current;
        synchronized (this) {
            if (closed) return false;
            if (isReady()) return true;
            if (standby == null && active.isEmpty()) prewarm();
            current = health;
        }
        try {
            return current.handshake.get() && isReady();
        } catch (ExecutionException failed) {
            return false;
        }
    }

    // Process.start returns before the SDK import. At most one extra Node process is idle.
    synchronized void prewarm() {
        if (closed || standby != null) return;
        try {
            standby = launch(true);
            standby.process.onExit().thenAccept(this::discardDeadStandby);
        } catch (IOException unavailable) {
            health = SdkHealth.DOWN;
            LOG.warn("PI_PREWARM_UNAVAILABLE");
        }
    }

    private synchronized void discardDeadStandby(Process child) {
        if (standby != null && standby.process == child) {
            Worker unused = standby;
            standby = null;
            health = SdkHealth.DOWN;
            unused.discard();
            // Recover a lost, unused worker once. A broken SDK must not cause a restart loop.
            if (!closed && !replacedIdle) {
                replacedIdle = true;
                refill.execute(this::prewarm);
            }
        }
    }

    private synchronized Worker acquire() throws IOException {
        if (closed) throw new IOException("PI_WORKER_CLOSED");
        Worker worker = standby;
        standby = null;
        if (worker != null && !worker.process.isAlive()) {
            health = SdkHealth.DOWN;
            worker.discard();
            worker = null;
        }
        if (worker == null) worker = launch(false);
        active.add(worker.process);
        replacedIdle = false;
        return worker;
    }

    // Avoid racing the foreground SDK import with a second copy. Overlap the next
    // unused process with model I/O instead. A failed startup still gets one refill.
    private synchronized void replenish() {
        if (!closed && standby == null) refill.execute(this::prewarm);
    }

    @Override public void close() {
        Worker unused;
        Set<Process> running;
        synchronized (this) {
            if (closed) return;
            closed = true;
            health = SdkHealth.DOWN;
            refill.shutdownNow();
            running = Set.copyOf(active);
            unused = standby;
            standby = null;
        }
        running.forEach(PiNativeWorker::terminate);
        if (unused != null) unused.discard();
    }

    // Do not wait on a process stream lock when a large frame is blocked in write().
    private static void terminate(Process process) {
        if (process.isAlive()) process.toHandle().destroyForcibly();
    }

    private static final class Worker implements AutoCloseable {
        final Process process;
        final Path home;
        final boolean prewarmed;
        final long launchedAt;
        volatile long readyAt;
        final CompletableFuture<BufferedInputStream> ready = new CompletableFuture<>();

        Worker(Process process, Path home, boolean prewarmed, long launchedAt) {
            this.process = process;
            this.home = home;
            this.prewarmed = prewarmed;
            this.launchedAt = launchedAt;
        }

        void watchStartup(long startupMillis) {
            // Start the watchdog at launch, even if this standby is never claimed.
            ready.orTimeout(startupMillis, TimeUnit.MILLISECONDS).whenComplete((in, failure) -> {
                if (failure != null) terminate(process);
            });
            var reader = new Thread(() -> {
                try {
                    var in = new BufferedInputStream(process.getInputStream());
                    var frame = receive(in, 64);
                    if (frame.size() != 1 || !"ready".equals(frame.path("op").textValue()))
                        throw new IOException("PI_WORKER_NOT_READY");
                    readyAt = System.nanoTime();
                    ready.complete(in);
                } catch (IOException | RuntimeException failed) {
                    ready.completeExceptionally(failed);
                }
            }, "studio-pi-ready");
            reader.setDaemon(true);
            reader.start();
        }

        BufferedInputStream awaitReady() throws IOException, InterruptedException {
            try { return ready.get(); }
            catch (ExecutionException failed) { throw new IOException("PI_WORKER_NOT_READY", failed); }
        }

        @Override public void close() throws IOException {
            terminate(process);
            try {
                if (process.waitFor(2, TimeUnit.SECONDS)) {
                    cleanup(home);
                    return;
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
            // Never remove the private home of a child that has not exited.
            process.onExit().thenRun(() -> {
                try { cleanup(home); }
                catch (IOException failed) { LOG.warn("PI_DEFERRED_CLEANUP_FAILED"); }
            });
        }

        void discard() {
            try { close(); }
            catch (IOException failed) { LOG.warn("PI_STANDBY_CLEANUP_FAILED"); }
        }
    }

    private static void cleanup(Path home) throws IOException {
        try (var paths = Files.walk(home)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private Worker launch(boolean prewarmed) throws IOException {
        var home = PrivateFiles.temporaryDirectory("studio-pi-").toRealPath();
        Worker worker = null;
        try {
            var command = new ProcessBuilder(node.toString(), "--permission", "--max-old-space-size=256",
                    "--allow-fs-read="+directory, "--allow-fs-read="+home, "--allow-fs-write="+home,
                    directory.resolve("worker.mjs").toString(), "--prewarm");
            command.environment().clear();
            command.environment().put("HOME", home.toString());
            command.environment().put("TMPDIR", home.toString());
            if (java.io.File.separatorChar == '\\') {
                command.environment().put("USERPROFILE", home.toString());
                command.environment().put("TEMP", home.toString());
                command.environment().put("TMP", home.toString());
            }
            command.environment().put("PI_OFFLINE", "1");
            command.directory(home.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            long launchedAt = System.nanoTime();
            worker = new Worker(launcher.start(command), home, prewarmed, launchedAt);
            worker.watchStartup(startupMillis);
            health = new SdkHealth(isReady(), worker.ready.handle((in, failure) -> failure == null));
            return worker;
        } catch (IOException | RuntimeException | Error failure) {
            health = SdkHealth.DOWN;
            if (worker == null) cleanup(home);
            else worker.discard();
            throw failure;
        }
    }

    interface Callback { ObjectNode respond(JsonNode frame) throws Exception; }

    // Fixed labels and monotonic intervals only. Never log request IDs, paths or SDK frames.
    private final class Startup {
        final Worker worker;
        final long start;
        final long acquired = System.nanoTime();
        final String source;
        final boolean alreadyReady;
        long ready;
        long sent;
        boolean observed;

        Startup(Worker worker, long start) {
            this.worker = worker;
            this.start = start;
            source = worker.prewarmed ? "standby" : "cold";
            alreadyReady = worker.ready.isDone() && !worker.ready.isCompletedExceptionally();
        }

        void callback() {
            if (observed) return;
            long received = System.nanoTime();
            observed = true;
            replenish();
            LOG.info("pi_worker_first_callback source={} readyAtAcquire={} acquireMs={} "
                    + "startupMs={} readyWaitMs={} dispatchMs={} callbackWaitMs={} totalMs={}",
                    source, alreadyReady, ms(acquired - start), ms(worker.readyAt - worker.launchedAt),
                    ms(ready - acquired), ms(sent - ready), ms(received - sent), ms(received - start));
        }

        void finish(boolean cancelled, long deadline) {
            if (observed) return;
            long now = System.nanoTime();
            replenish();
            LOG.warn("pi_worker_no_callback source={} readyAtAcquire={} acquireMs={} ready={} "
                    + "cancelled={} deadlineReached={} elapsedWithCleanupMs={}", source, alreadyReady,
                    ms(acquired - start), worker.readyAt != 0, cancelled, now >= deadline, ms(now - start));
        }
    }

    ObjectNode turn(ObjectNode request, byte[] saved, Callback callback, AtomicBoolean cancelled,
            long deadline) throws Exception {
        if (saved != null) {
            var value = JSON.readTree(saved);
            if (!value.isObject() || value.isEmpty()) throw new IOException("PI_STATE_INVALID");
            request.set("checkpoint", value);
        }
        if (cancelled.get() || System.nanoTime() >= deadline) throw new InterruptedException();
        long start = System.nanoTime();
        var worker = acquire();
        var startup = new Startup(worker, start);
        var child = worker.process;
        try (worker) {
            var guard = TIMER.scheduleWithFixedDelay(() -> {
                if (cancelled.get() || System.nanoTime() >= deadline) terminate(child);
            }, 100, 100, TimeUnit.MILLISECONDS);
            try (var in = worker.awaitReady(); var out = child.getOutputStream()) {
                startup.ready = System.nanoTime();
                if (cancelled.get() || System.nanoTime() >= deadline) throw new InterruptedException();
                send(out, request);
                startup.sent = System.nanoTime();
                request.remove("checkpoint");
                while (!cancelled.get()) {
                    ObjectNode frame = receive(in, MAX_FRAME);
                    if (!request.get("id").equals(frame.get("id"))) throw new IOException("PI_TURN_MISMATCH");
                    if ("done".equals(frame.path("op").asText())) {
                        if (frame.size()!=4 || !frame.path("checkpoint").isObject()
                                || frame.path("checkpoint").isEmpty() || !frame.path("output").isTextual()
                                || !child.waitFor(5,TimeUnit.SECONDS) || child.exitValue()!=0)
                            throw new IOException("PI_TURN_INCOMPLETE");
                        return frame;
                    }
                    startup.callback();
                    send(out,callback.respond(frame));
                }
                throw new InterruptedException();
            } finally {
                guard.cancel(false);
            }
        } finally {
            synchronized (this) { active.remove(child); }
            startup.finish(cancelled.get(), deadline);
        }
    }

    private static long ms(long nanos) { return TimeUnit.NANOSECONDS.toMillis(nanos); }

    static byte[] checkpoint(ObjectNode result) throws IOException {
        var bytes = JSON.writeValueAsBytes(result.remove("checkpoint"));
        if (bytes.length > MAX_STATE) throw new IllegalStateException("PI_STATE_TOO_LARGE");
        return bytes;
    }

    private static void send(OutputStream out, ObjectNode frame) throws IOException {
        var bytes = JSON.writeValueAsBytes(frame);
        if (bytes.length > MAX_FRAME) throw new IOException("PI_FRAME_TOO_LARGE");
        out.write(bytes);
        out.write('\n');
        out.flush();
    }

    private static ObjectNode receive(InputStream input, int limit) throws IOException {
        var line = new ByteArrayOutputStream();
        for (int c; (c=input.read())!=-1 && line.size()<=limit;) {
            if (c=='\n') {
                if (JSON.readTree(line.toByteArray()) instanceof ObjectNode message) return message;
                break;
            }
            line.write(c);
        }
        throw new IOException("PI_WORKER_PROTOCOL_ERROR");
    }
}
