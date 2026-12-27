package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Only wakes existing stream readers. The authoritative result remains in the builder store. */
final class BuilderOperationSignals {
    private record Operation(WorkspacePrincipal owner, String session, String key) {}

    private final Map<Operation, Set<CountDownLatch>> listeners = new HashMap<>();

    ObjectNode follow(WorkspacePrincipal owner, String session, String key, int waitMs,
            Callable<ObjectNode> snapshot) throws Exception {
        var operation = new Operation(owner, session, key);
        var signal = new CountDownLatch(1);
        // Subscribe before reading so a commit between the read and the wait cannot be missed.
        synchronized (listeners) {
            listeners.computeIfAbsent(operation, ignored -> new HashSet<>()).add(signal);
        }
        try {
            var initial = snapshot.call();
            if (!key.equals(initial.at("/queue/runningKey").asText())) return initial;
            // Another platform instance can commit without notifying this process.
            // In either case, read the durable result once before reporting uncertainty.
            signal.await(waitMs, TimeUnit.MILLISECONDS);
            var result = snapshot.call();
            if (key.equals(result.at("/queue/runningKey").asText()))
                throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw fail(409, "BUILDER_DELIVERY_RESULT_UNKNOWN");
        } finally {
            synchronized (listeners) {
                var subscribers = listeners.get(operation);
                subscribers.remove(signal);
                if (subscribers.isEmpty()) listeners.remove(operation);
            }
        }
    }

    void completed(WorkspacePrincipal owner, String session, String key) {
        synchronized (listeners) {
            var subscribers = listeners.get(new Operation(owner, session, key));
            if (subscribers != null) subscribers.forEach(CountDownLatch::countDown);
        }
    }
}
