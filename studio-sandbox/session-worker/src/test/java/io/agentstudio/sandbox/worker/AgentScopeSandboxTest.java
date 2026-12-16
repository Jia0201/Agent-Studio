package io.agentstudio.sandbox.worker;

import static org.junit.jupiter.api.Assertions.*;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerFilesystemSpec;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxState;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

/** Exercise the upstream pre-start state API only. No Docker daemon or CLI is used. */
class AgentScopeSandboxTest {
    @Test
    void sessionKeyAloneDoesNotEncodeOwnerOrAgent() {
        var a = RuntimeContext.builder().sessionId("one").userId("alice").build();
        var b = RuntimeContext.builder().sessionId("one").userId("bob").build();
        var first = SandboxIsolationKey.resolve(IsolationScope.SESSION, a, "agent1").orElseThrow();
        var second = SandboxIsolationKey.resolve(IsolationScope.SESSION, b, "agent2").orElseThrow();
        assertEquals(first, second);
    }

    @Test
    void officialManagerRoundTripsThreeIndependentSlotsWithoutStartingDocker() throws Exception {
        var spec = new DockerFilesystemSpec()
                .image("studio/probe@sha256:" + "a".repeat(64))
                .memorySizeBytes(536870912L).cpuCount(1L).network("none")
                .additionalRunArgs("--runtime=runsc", "--read-only", "--cap-drop=ALL")
                .isolationScope(IsolationScope.SESSION);
        var context = spec.toSandboxContext();
        var store = new SessionSandboxStateStore(new InMemoryAgentStateStore(), "probe");
        var manager = new SandboxManager(context.getClient(), store, "probe");
        var seen = new HashSet<String>();
        for (var kind : RuntimeKind.values()) {
            var request = RuntimeContext.builder().sessionId(kind.id() + "-slot").build();
            var first = manager.acquire(context, request);
            var state = (DockerSandboxState) first.getSandbox().getState();
            assertTrue(seen.add(state.getSessionId()));
            assertNull(state.getContainerId());
            assertEquals("none", state.getNetwork());
            assertTrue(state.getAdditionalRunArgs().contains("--runtime=runsc"));
            manager.persistState(first, context, request);
            first.getLease().close();
            var resumed = manager.acquire(context, request);
            assertEquals(state.getSessionId(), resumed.getSandbox().getState().getSessionId());
            resumed.getLease().close();
            manager.clearState(context, request);
            var key = SandboxIsolationKey.resolve(IsolationScope.SESSION, request, "probe").orElseThrow();
            assertTrue(store.load(key).isEmpty());
        }
        assertEquals(3, seen.size());
    }
}
