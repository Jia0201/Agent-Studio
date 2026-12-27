package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.gateway.IsolatedRuntimeState.Run;
import io.agentstudio.agent.runtime.gateway.IsolatedRuntimeState.Session;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

final class TurnLifecycleTest {
    private static final String OWNER = "tenant/space/user";

    private static Run turn() {
        var run = new Run(new TurnFiles(OWNER, "session", null), null, "session", new InMemoryEventStore(),
                TurnEvents.Policy.METADATA, System.nanoTime(), null, new LoopGuard.Policy(3, 5));
        run.deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
        return run;
    }

    private static Session session() throws Exception {
        var spec = new RuntimeAgentSpec("agent", "tenant", "space", "test", "Test", "model", "test",
                3, "ws", List.of(), List.of(), Map.of(), JSON.createObjectNode());
        var chat = new RuntimeChatSession("chat", "session", "session", spec.id(), "tenant", "space", "test",
                RuntimeKind.AGENTSCOPE, Instant.now());
        return new Session(OWNER, spec, chat, null);
    }

    @Test void completedAnswerCannotWinWhenTheDeadlinePassesBeforePublication() {
        var run = turn();
        assertTrue(run.renewable());
        run.deadline = System.nanoTime() - 1;
        assertFalse(run.renewable());
        var terminal = JSON.createObjectNode();
        assertEquals("failed", run.finish(true, terminal));
        assertEquals("TEAM_EXECUTION_TIMEOUT", terminal.path("code").asText());
        assertThrows(IllegalStateException.class, () -> run.finish(true, terminal));
        var live = turn();
        assertEquals("succeeded", live.finish(true, JSON.createObjectNode()));
        assertFalse(live.renewable());
    }

    @Test void lostLeaseWinsOverAbortedToolAndLaterFailures() throws Exception {
        var run = turn();
        run.fail("RUNTIME_RUN_INTERRUPTED");
        run.cancel();
        run.fail("RUNTIME_TOOL_UNKNOWN");
        var terminal = JSON.createObjectNode();
        assertEquals("failed", run.finish(true, terminal));
        assertEquals("RUNTIME_RUN_INTERRUPTED", terminal.path("code").asText());
        TaskAcceptance.read(session().spec, null).failed(terminal, "failed");
        assertEquals("unknown", terminal.path("business_status").asText());
    }

    @Test void userCancellationStopsRenewalEvenIfTheWorkerHasNotReturned() {
        var run = turn();
        var timer = new ScheduledThreadPoolExecutor(1);
        try {
            run.heartbeat = timer.scheduleWithFixedDelay(() -> fail("unexpected heartbeat"), 1, 1, TimeUnit.DAYS);
            run.cancel();
            assertTrue(run.heartbeat.isCancelled());
            assertFalse(run.renewable());
            assertEquals("cancelled", run.finish(true, JSON.createObjectNode()));
        } finally {
            timer.shutdownNow();
        }
    }

    @Test void unfinishedPreparationRespectsTurnDeadlineAndNeverInstallsLateState() throws Exception {
        var state = session();
        var pending = state.preparing = new CompletableFuture<>();
        var run = turn();
        run.deadline = System.nanoTime() - 1;
        assertThrows(TimeoutException.class, () -> state.awaitPreparation(run, 60_000));
        assertTrue(run.timedOut);
        assertNull(state.preparing);
        var late = session();
        late.conversation = late.newConversation();
        pending.complete(late);
        assertNull(state.conversation);
    }

    @Test void preparationIsInterruptibleAndOptionalWhenOnlyItsOwnBudgetExpires() throws Exception {
        var state = session();
        var run = turn();
        state.preparing = new CompletableFuture<>();
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedException.class, () -> state.awaitPreparation(run, 60_000));
        } finally {
            Thread.interrupted();
        }
        assertNull(state.preparing);
        state.preparing = new CompletableFuture<>();
        assertFalse(state.awaitPreparation(run, 1));
        assertNull(state.preparing);
        assertTrue(run.renewable());
    }
}
