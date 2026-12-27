package io.agentstudio.platform.applications;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.BuiltinAgent;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.UserModelDefaults;
import io.agentstudio.platform.persistence.WorkspaceQueries;
import io.agentstudio.platform.resources.Resources;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** Warm authenticated builders on the bounded directory pool. Never submit a turn or open a chat. */
public final class BuilderPreloader {
    private static final Logger LOG = LoggerFactory.getLogger(BuilderPreloader.class);
    private static final List<BuiltinAgent> ASSISTANTS =
            List.of(BuiltinAgent.AGENT, BuiltinAgent.SKILL, BuiltinAgent.CARD);
    private record Target(WorkspacePrincipal scope, String deployment) {}
    private final LinkedHashMap<Target, Long> recent = new LinkedHashMap<>();
    private final Resources resources;
    private final ExecutionLinks links;
    private final Executor workers;

    BuilderPreloader(Resources resources, ExecutionLinks links, Executor workers) {
        this.resources = resources;
        this.links = links;
        this.workers = workers;
    }

    private boolean enabled() {
        return workers != null && links != null && links.scopedGatewayConfigured() && links.pushesTurns();
    }

    public void start(String configured) {
        if (enabled()) submit(() -> page("", "", configured));
    }

    private void page(String user, String space, String configured) throws Exception {
        long now = System.currentTimeMillis();
        var rows = WorkspaceQueries.activeMembers(resources.db, now, now - Accounts.SESSION_IDLE_MS, user, space);
        for (var row : rows) {
            var member = Accounts.actor(row, null);
            submit(() -> {
                var catalog = BuilderCatalog.modelsOnly(resources, member);
                String preferred = new UserModelDefaults(resources.db).get(member.memberPrincipal());
                catalog(member, catalog.recommendedModel(preferred, configured));
            });
        }
        if (rows.size() == 24) {
            var last = Accounts.actor(rows.get(rows.size() - 1), null);
            submit(() -> page(last.userId(), last.spaceId(), configured));
        }
    }

    // Coalesce workbench refreshes only. A send always checks current access, revision and gateway epoch.
    void catalog(Accounts.Actor actor, String deployment) {
        if (deployment == null || !enabled()) return;
        var target = new Target(actor.principal(), deployment);
        long now = System.nanoTime();
        synchronized (recent) {
            Long previous = recent.get(target);
            if (previous != null && now - previous < TimeUnit.SECONDS.toNanos(30)) return;
            recent.put(target, now);
            if (recent.size() > 512) recent.remove(recent.keySet().iterator().next());
        }
        // Do not keep a login credential or profile in the executor queue.
        var member = new Accounts.Actor(actor.userId(), actor.spaceId(), actor.tenantId(), actor.role(),
                actor.tenantRole(), false, null, "", "", "");
        if (!submit(() -> {
            boolean done = false;
            try {
                done = prepare(member, deployment);
            } finally {
                if (!done) forget(target, now);
            }
        })) forget(target, now);
    }

    private void forget(Target key, long timestamp) {
        synchronized (recent) {
            recent.remove(key, timestamp);
        }
    }

    private boolean prepare(Accounts.Actor actor, String deployment) throws Exception {
        var runtime = links.builderRuntime(resources);
        var model = runtime.builderModel(actor, deployment);
        boolean storage = links.sessionFiles() != null;
        boolean complete = true;
        for (var assistant : ASSISTANTS) {
            if (Thread.currentThread().isInterrupted()) return false;
            try {
                long start = System.nanoTime();
                String prompt = switch (assistant) {
                    case AGENT -> BuilderProposal.systemPrompt();
                    case SKILL -> SkillBuilderModel.runtimePrompt(
                            SkillBuilderAgent.systemPrompt(), storage, model.usesResponses());
                    case CARD -> {
                        var settings = new A2uiCardsApi(resources, links, false).getSettings(actor).path("settings");
                        yield A2uiCardsApi.runtimePrompt(A2uiCardsApi.allowedComponents(settings));
                    }
                    default -> throw new IllegalArgumentException("Unknown builder");
                };
                runtime.preload(actor, assistant, model, prompt);
                LOG.info("builder_preload assistant={} durationMs={}", assistant,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            } catch (InterruptedException stopped) {
                throw stopped;
            } catch (Exception unavailable) {
                complete = false;
                LOG.warn("builder_preload deferred assistant={} error={}", assistant,
                        unavailable.getClass().getSimpleName());
            }
        }
        return complete;
    }

    @FunctionalInterface
    private interface Task { void run() throws Exception; }

    private boolean submit(Task task) {
        try {
            workers.execute(() -> {
                try {
                    task.run();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (Exception unavailable) {
                    LOG.warn("builder_preload deferred error={}", unavailable.getClass().getSimpleName());
                }
            });
            return true;
        } catch (RejectedExecutionException busy) {
            return false; // The exact same registration is available during normal dispatch.
        }
    }
}
