package io.agentstudio.sandbox.worker;

import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.subagent.task.WorkspaceTaskRepository;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

/** A per-turn Harness with exactly the members from the pinned team definition. */
public final class FixedTeamHarness implements AutoCloseable {
    private final HarnessAgent agent;
    private final WorkspaceTaskRepository tasks;

    public FixedTeamHarness(HarnessAgent.Builder builder, Path workspace, String name, List<SubagentEntry> entries) {
        // The built-in registry adds general-purpose and workspace agents. Never enable
        // it alongside our fixed registry, even when running with a patched Harness.
        builder.name(name).workspace(workspace).disableSubagents().disableDynamicSubagents();
        if (entries.isEmpty()) {
            tasks = null;
            agent = builder.build();
            return;
        }
        var names = new HashSet<String>();
        for (var entry : entries) {
            if (entry == null || !names.add(entry.name())) {
                throw new IllegalArgumentException("Duplicate or null fixed subagent");
            }
        }
        // This constructor only binds the turn's local path. Harness owns the workspace index.
        var manager = new WorkspaceManager(workspace);
        tasks = new WorkspaceTaskRepository(manager, name);
        try {
            var members = new SubagentsMiddleware(List.copyOf(entries), tasks, manager);
            var toolkit = new Toolkit();
            members.getTools().forEach(toolkit::registerTool);
            agent = builder.middleware(members).toolkit(toolkit).build();
        } catch (RuntimeException | Error failure) {
            tasks.shutdown();
            throw failure;
        }
    }

    public HarnessAgent agent() {
        return agent;
    }

    @Override
    public void close() {
        try {
            agent.close();
        } finally {
            // Harness only manages repositories for its own built-in registry.
            if (tasks != null) tasks.shutdown();
        }
    }
}
