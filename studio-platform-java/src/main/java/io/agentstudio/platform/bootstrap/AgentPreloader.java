package io.agentstudio.platform.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Best-effort registration on the directory's existing bounded executor. No session or turn. */
final class AgentPreloader {
    private static final Logger LOG = LoggerFactory.getLogger(AgentPreloader.class);
    private final ConfigurationStore store;
    private final ExecutionLinks links;
    private final Executor workers;

    AgentPreloader(ConfigurationStore store, ExecutionLinks links, Executor workers) {
        this.store = store;
        this.links = links;
        this.workers = workers;
    }

    void saved(WorkspacePrincipal owner, JsonNode saved) {
        if (ready(saved)) submit(() -> links.preloadSaved(owner, saved));
    }

    void start() {
        submit(() -> page(0));
    }

    private void page(long after) {
        try {
            var batch = store.deployedPage(after);
            for (var revision : batch.revisions()) {
                if (Thread.currentThread().isInterrupted()) return;
                var saved = revision.saved();
                if (ready(saved)) links.preloadSaved(revision.owner(), saved);
            }
            // Yield to other queued work between batches.
            long next = batch.nextRow();
            if (next > after) submit(() -> page(next));
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.warn("Deployment preload deferred ({})", unavailable.getClass().getSimpleName());
        }
    }

    static boolean ready(JsonNode saved) {
        var members = saved.at("/definition/members");
        if (!members.isArray() || members.isEmpty()) return false;
        for (var member : members)
            if (member.at("/model/id").asText("").isBlank()
                    || member.path("systemPrompt").asText("").isBlank()) return false;
        return true;
    }

    private void submit(Runnable task) {
        try {
            workers.execute(task);
        } catch (RejectedExecutionException busy) {
            // StudioExecutors counts rejections. The first session can prepare the same revision.
        }
    }
}
