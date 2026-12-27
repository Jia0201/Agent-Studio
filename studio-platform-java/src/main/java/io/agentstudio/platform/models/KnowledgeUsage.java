package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.concurrent.Callable;

/** One job or retrieval. Retains counters only and never reads a process-wide traffic delta. */
public final class KnowledgeUsage {
    private static final ThreadLocal<KnowledgeUsage> CURRENT = new ThreadLocal<>();
    private int calls, reported;
    private long tokens, nanos;

    public JsonNode collect(Callable<JsonNode> operation) throws Exception {
        var before = CURRENT.get();
        CURRENT.set(this);
        try {
            return operation.call();
        } finally {
            if (before == null) CURRENT.remove();
            else CURRENT.set(before);
        }
    }

    static void record(long start, long count) {
        var scoped = CURRENT.get();
        if (scoped == null) return;
        scoped.calls++;
        if (count >= 0) {
            scoped.reported++;
            scoped.tokens += count;
        }
        scoped.nanos += System.nanoTime() - start;
    }

    static long count(JsonNode usage) {
        if (usage == null) return -1;
        long total = usage.path("total_tokens").asLong(-1);
        if (total >= 0) return total;
        long input = Math.max(usage.path("input_tokens").asLong(-1), usage.path("prompt_tokens").asLong(-1));
        long output = Math.max(usage.path("output_tokens").asLong(-1), usage.path("completion_tokens").asLong(-1));
        return input < 0 && output < 0 ? -1 : Math.max(0, input) + Math.max(0, output);
    }

    public ObjectNode snapshot() {
        return JSON.createObjectNode().put("calls", calls).put("reported", reported).put("tokens", tokens)
                .put("elapsedMs", nanos / 1_000_000);
    }
}
