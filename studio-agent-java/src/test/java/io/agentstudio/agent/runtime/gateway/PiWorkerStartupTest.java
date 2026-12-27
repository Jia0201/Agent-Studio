package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.LoggerFactory;

/** Restricted Node process with a controlled ready gate. PiNativeWorkerTest covers the real SDK. */
@EnabledIfEnvironmentVariable(named = "STUDIO_TEST_PI_SDK_DIR", matches = ".+")
final class PiWorkerStartupTest {
    private static final String SCRIPT = """
            const input = require('node:readline').createInterface({input: process.stdin});
            const send = frame => process.stdout.write(JSON.stringify(frame) + '\\n');
            input.on('line', line => {
              if (line === 'ready') return send({op:'ready'});
              if (line === 'exit') return process.exit(1);
              const {op, id} = JSON.parse(line);
              if (op === 'turn') return send({op:'model', id, messages:['private-frame']});
              send({op:'done', id, output:'ok', checkpoint:{v:1}});
              input.close();
              process.stdin.destroy();
            });
            """;
    private final LinkedBlockingQueue<Process> launches = new LinkedBlockingQueue<>();

    private PiNativeWorker worker() {
        var env = Map.of("STUDIO_PI_NODE", System.getenv("STUDIO_TEST_PI_NODE"),
                "STUDIO_PI_SDK_DIR", System.getenv("STUDIO_TEST_PI_SDK_DIR"));
        return PiNativeWorker.configured(env, command -> {
            var args = command.command();
            args.set(args.size() - 2, "-e");
            args.set(args.size() - 1, SCRIPT);
            var process = command.start();
            launches.add(process);
            return process;
        });
    }

    private Process next() throws InterruptedException {
        var process = launches.poll(10, TimeUnit.SECONDS);
        assertNotNull(process);
        return process;
    }

    private static void signal(Process process, String signal) throws IOException {
        process.getOutputStream().write((signal + "\n").getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().flush();
    }

    private String turn(PiNativeWorker pi) throws Exception {
        var request = JSON.createObjectNode().put("op", "turn").put("id", "private-id").put("text", "private-text");
        return pi.turn(request, null, frame -> {
            // The replacement can import its SDK while the model is still busy.
            signal(next(), "ready");
            return JSON.createObjectNode().put("op", "result").put("id", frame.get("id").asText());
        }, new AtomicBoolean(), System.nanoTime() + TimeUnit.SECONDS.toNanos(30)).path("output").asText();
    }

    @Test void noCompetingRefillDuringStartupAndNoPrivateDataInTiming() throws Exception {
        var log = (Logger) LoggerFactory.getLogger(PiNativeWorker.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        log.addAppender(appender);
        try (var pi = worker()) {
            var first = new FutureTask<>(() -> turn(pi));
            new Thread(first, "controlled-pi-turn").start();
            var cold = next();
            assertNull(launches.poll(250, TimeUnit.MILLISECONDS));
            signal(cold, "ready");
            assertEquals("ok", first.get(15, TimeUnit.SECONDS));
            assertEquals("ok", turn(pi));
            var timings = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith("pi_worker_first_callback ")).toList();
            assertEquals(2, timings.size());
            assertTrue(timings.get(0).contains("source=cold readyAtAcquire=false"));
            assertTrue(timings.get(1).contains("source=standby"));
            for (String line : timings) {
                assertTrue(line.matches("pi_worker_first_callback source=(cold|standby) readyAtAcquire=(true|false)"
                        + " acquireMs=[0-9]+ startupMs=[0-9]+ readyWaitMs=[0-9]+ dispatchMs=[0-9]+"
                        + " callbackWaitMs=[0-9]+ totalMs=[0-9]+"));
            }
        } finally {
            log.detachAppender(appender);
            appender.stop();
        }
    }

    @Test void beforeReadyExitStillReplenishesWithoutReplaying() throws Exception {
        try (var pi = worker()) {
            var first = new FutureTask<>(() -> assertThrows(IOException.class, () -> turn(pi)));
            new Thread(first, "controlled-pi-early-exit").start();
            signal(next(), "exit");
            first.get(15, TimeUnit.SECONDS);
            signal(next(), "ready");
            assertEquals("ok", turn(pi));
        }
    }
}
