package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** The real restricted Node worker, with a synthetic model callback and no network. */
@EnabledIfEnvironmentVariable(named = "STUDIO_TEST_PI_SDK_DIR", matches = ".+")
final class PiNativeWorkerTest {
    private final Path sdk = Path.of(System.getenv("STUDIO_TEST_PI_SDK_DIR"));

    private record Spawn(Process process, Path home) {
        void awaitReleased() throws Exception {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (Files.exists(home) && System.nanoTime() < end) Thread.sleep(10);
            assertReleased();
        }

        void assertReleased() {
            assertFalse(process.isAlive());
            assertFalse(Files.exists(home));
        }
    }
    private final LinkedBlockingQueue<Spawn> launches = new LinkedBlockingQueue<>();

    // Observe only the restricted children launched by this test, not an OS process listing.
    private Process launch(ProcessBuilder command) throws IOException {
        var process = command.start();
        launches.add(new Spawn(process, command.directory().toPath()));
        return process;
    }

    private Spawn standby() throws InterruptedException {
        var worker = launches.poll(10, TimeUnit.SECONDS);
        assertNotNull(worker, "missing standby");
        return worker;
    }

    private Map<String,String> environment() {
        return Map.of("STUDIO_PI_SDK_DIR", sdk.toString(), "STUDIO_PI_NODE", System.getenv("STUDIO_TEST_PI_NODE"));
    }

    private PiNativeWorker configured() {
        return PiNativeWorker.configured(environment(), this::launch);
    }

    private static ObjectNode request() {
        var request = JSON.createObjectNode().put("id", UUID.randomUUID().toString().replace("-", ""))
                .put("op", "turn").put("runtime", "pi").put("text", "synthetic");
        request.putObject("init").put("systemPrompt", "controlled").put("maxIters", 2).putArray("tools");
        return request;
    }

    private static long deadline() { return System.nanoTime() + TimeUnit.SECONDS.toNanos(30); }

    @Test void checkpointCompatibilityDoesNotAllowAnOutdatedSdk(@TempDir Path oldSdk) throws Exception {
        assertEquals("pi-coding-agent-1.10.0", RuntimeKind.NATIVE_PI);
        var pkg = oldSdk.resolve("node_modules/@earendil-works/pi-coding-agent/package.json");
        Files.createDirectories(pkg.getParent());
        Files.writeString(pkg, "{\"version\":\"1.10.0\"}");
        Files.copy(sdk.resolve("worker.mjs"), oldSdk.resolve("worker.mjs"));
        var env = Map.of("STUDIO_PI_NODE", System.getenv("STUDIO_TEST_PI_NODE"),
                "STUDIO_PI_SDK_DIR", oldSdk.toRealPath().toString());
        assertThrows(IllegalArgumentException.class, () -> PiNativeWorker.configured(env, this::launch));
        assertTrue(launches.isEmpty());
    }

    @Test void missingSdkModulesNeverMakePiAvailable(@TempDir Path incomplete) throws Exception {
        var pkg = Path.of("node_modules", "@earendil-works", "pi-coding-agent", "package.json");
        Files.createDirectories(incomplete.resolve(pkg).getParent());
        for (var file : List.of(pkg, Path.of("worker.mjs"), Path.of("session.mjs")))
            Files.copy(sdk.resolve(file), incomplete.resolve(file));
        var env = Map.of("STUDIO_PI_NODE", System.getenv("STUDIO_TEST_PI_NODE"),
                "STUDIO_PI_SDK_DIR", incomplete.toRealPath().toString());
        var node = new SessionNode(Map.of(), "127.0.0.1");
        try (var engine = new IsolatedRuntimeEngine(RuntimeKind.PI,
                node, null, PiNativeWorker.configured(env, this::launch), true)) {
            standby().awaitReleased();
            standby().awaitReleased();
            assertFalse(engine.isAvailable());
            assertTrue(launches.isEmpty());
        }
    }

    @Test void eachStandbyIsClaimedOnceAndCleanupSurvivesCallbackFailure() throws Exception {
        var pi = configured();
        Spawn unused;
        try (pi) {
            pi.prewarm();
            pi.prewarm();
            var first = standby();
            assertTrue(launches.isEmpty());
            var completed = pi.turn(request(), null, frame -> {
                assertTrue(first.process().isAlive());
                assertEquals("model", frame.path("op").asText());
                var reply = JSON.createObjectNode().put("op", "result").put("id", frame.get("id").asText());
                reply.putObject("value").put("text", "ok").put("reasoning", "")
                        .put("finishReason", "stop").putArray("toolCalls");
                return reply;
            }, new AtomicBoolean(), deadline());
            assertEquals("ok", completed.path("output").asText());
            first.assertReleased();
            var second = standby();
            assertNotEquals(first.home(), second.home());
            var calls = new AtomicInteger();
            var failure = assertThrows(IOException.class, () -> pi.turn(request(), null, frame -> {
                calls.incrementAndGet();
                throw new IOException("controlled");
            }, new AtomicBoolean(), deadline()));
            assertEquals("controlled", failure.getMessage());
            assertEquals(1, calls.get());
            second.assertReleased();
            unused = standby();
        }
        pi.close();
        pi.prewarm();
        unused.assertReleased();
        assertTrue(launches.isEmpty());
        assertThrows(IOException.class, () -> pi.turn(request(), null, frame -> fail(), new AtomicBoolean(), deadline()));
    }

    @Test void cancellationBeforeDispatchDoesNotConsumeTheStandby() throws Exception {
        Spawn before;
        try (var pi = configured()) {
            pi.prewarm();
            before = standby();
            assertThrows(InterruptedException.class,
                    () -> pi.turn(request(), null, frame -> fail(), new AtomicBoolean(true), deadline()));
            assertTrue(before.process().isAlive());
        }
        before.assertReleased();
        assertTrue(launches.isEmpty());
    }

    @Test void unexpectedStandbyExitIsCleanedAndReplacedBeforeAnotherTurn() throws Exception {
        Spawn next;
        try (var pi = configured()) {
            pi.prewarm();
            var first = standby();
            first.process().destroyForcibly();
            next = standby();
            first.assertReleased();
            assertNotEquals(first.home(), next.home());
        }
        next.assertReleased();
        assertTrue(launches.isEmpty());
    }

    @Test void stalledBootTimesOutWithoutARequestAndReplenishmentIsBounded() throws Exception {
        try (var pi = PiNativeWorker.configured(environment(), command -> {
            var args = command.command();
            // Keep the restricted child alive without a ready frame.
            args.set(args.size() - 2, "-e");
            args.set(args.size() - 1, "process.stdin.resume()");
            return launch(command);
        }, 250)) {
            pi.prewarm();
            var first = standby();
            var replacement = standby();
            first.assertReleased();
            replacement.awaitReleased();
            assertNull(launches.poll(500, TimeUnit.MILLISECONDS), "a failed SDK must not keep restarting");
        }
    }

    @Test void shutdownDoesNotWaitForAModelCallbackAndDoesNotReplay() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var pi = configured()) {
            pi.prewarm();
            var active = standby();
            var turn = new FutureTask<>(() -> pi.turn(request(), null, frame -> {
                calls.incrementAndGet();
                started.countDown();
                if (!release.await(20, TimeUnit.SECONDS)) fail("model callback was not released");
                return JSON.createObjectNode();
            }, new AtomicBoolean(), deadline()));
            var caller = new Thread(turn, "pi-shutdown-test");
            caller.setDaemon(true);
            caller.start();
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                var spare = standby();
                assertTimeoutPreemptively(Duration.ofSeconds(4), pi::close);
                assertTrue(active.process().waitFor(3, TimeUnit.SECONDS));
                spare.assertReleased();
            } finally {
                release.countDown();
            }
            assertThrows(ExecutionException.class, () -> turn.get(5, TimeUnit.SECONDS));
            active.awaitReleased();
            assertEquals(1, calls.get());
            assertTrue(launches.isEmpty());
        }
    }

    @Test void failedGatewayStorageSetupClosesTheAlreadyCreatedEngine() throws Exception {
        var env = Map.of("STUDIO_ENV", "test", "STUDIO_SESSION_SANDBOX_MODE", "execution",
                "STUDIO_PI_NODE", System.getenv("STUDIO_TEST_PI_NODE"), "STUDIO_PI_SDK_DIR", sdk.toString());
        var config = RuntimeConfig.load(new String[]{"--runtime=pi", "--enabled-runtimes=pi", "--port=0"}, env);
        // No storage configuration, so startup must stop before attempting to open a socket.
        var error = assertThrows(IllegalArgumentException.class, () -> AgentRuntimeMain.createServer(config, env, this::launch));
        assertEquals("Private runtime storage configuration required", error.getMessage());
        standby().assertReleased();
        assertTrue(launches.isEmpty());
    }
}
