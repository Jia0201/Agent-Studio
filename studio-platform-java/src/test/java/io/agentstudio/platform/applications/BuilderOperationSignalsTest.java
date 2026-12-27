package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class BuilderOperationSignalsTest {
    private final WorkspacePrincipal owner = new WorkspacePrincipal("tenant", "space", "user");
    private final BuilderOperationSignals signals = new BuilderOperationSignals();

    private static ObjectNode snapshot(String key) {
        var result = JSON.createObjectNode();
        var queue = result.putObject("queue");
        if (key != null) queue.put("runningKey", key);
        return result;
    }

    @Test
    void commitDuringInitialReadIsNotLost() throws Exception {
        var reads = new AtomicInteger();
        var result = signals.follow(owner, "session", "qb-first", 5000, () -> {
            if (reads.incrementAndGet() == 1) {
                signals.completed(owner, "session", "qb-first");
                return snapshot("qb-first");
            }
            return snapshot("qb-next");
        });
        assertEquals(2, reads.get());
        assertEquals("qb-next", result.at("/queue/runningKey").asText());
    }

    @Test
    void unrelatedCompletionCannotWakeTheSubscriber() throws Exception {
        var reads = new AtomicInteger();
        long started = System.nanoTime();
        var failure = assertThrows(Failure.class, () ->
                signals.follow(owner, "session", "qb-first", 10, () -> {
                    reads.incrementAndGet();
                    signals.completed(new WorkspacePrincipal("other", "space", "user"), "session", "qb-first");
                    signals.completed(new WorkspacePrincipal("tenant", "other", "user"), "session", "qb-first");
                    signals.completed(new WorkspacePrincipal("tenant", "space", "other"), "session", "qb-first");
                    signals.completed(owner, "other", "qb-first");
                    signals.completed(owner, "session", "qb-other");
                    return snapshot("qb-first");
                }));
        assertEquals("BUILDER_DELIVERY_RESULT_UNKNOWN", failure.getMessage());
        assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(10));
        assertEquals(2, reads.get());
    }

    @Test
    void commitOnAnotherNodeIsVisibleAtTheDeadlineWithoutPolling() throws Exception {
        var reads = new AtomicInteger();
        var committed = snapshot(null);
        var result = signals.follow(owner, "session", "qb-first", 10,
                () -> reads.incrementAndGet() == 1 ? snapshot("qb-first") : committed);
        assertSame(committed, result);
        assertEquals(2, reads.get());
    }

    @Test
    void completedOperationReturnsTheScopedSnapshotImmediately() throws Exception {
        var committed = snapshot(null);
        assertSame(committed, signals.follow(owner, "session", "qb-first", 1000, () -> committed));
    }
}
