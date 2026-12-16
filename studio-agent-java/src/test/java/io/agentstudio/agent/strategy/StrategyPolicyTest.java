package io.agentstudio.agent.strategy;

import static io.agentstudio.agent.strategy.ExecutionMiddlewareTest.policy;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.*;
import io.agentscope.core.tool.ToolCallParam;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class StrategyPolicyTest {
    private static final Model NO_CALL = new Model() {
        public String getModelName() { return "controlled"; }
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            throw new AssertionError("An unverified dispatch must never reach a model");
        }
    };

    private static StrategyModel strategy(ObjectNode data) {
        return new StrategyModel(NO_CALL, data, 1000, 50);
    }

    @Test void aPinCannotRunOutsideTheOfficialMiddlewareChain() {
        var selected = strategy(policy());
        assertThrows(IllegalStateException.class, () -> selected.stream(List.of(), List.of(), null).blockFirst());
        assertThrows(IllegalArgumentException.class, () -> strategy(policy().put("steps", 0)));
        assertThrows(IllegalArgumentException.class, () -> strategy(policy().put("replans", 21)));
        assertThrows(IllegalArgumentException.class, () -> strategy(policy().put("rounds", 11)));
        assertThrows(IllegalArgumentException.class, () -> strategy(policy().put("parallelism", 9)));
        assertThrows(IllegalArgumentException.class, () -> strategy(policy().put("collaboration", "teams")));
    }

    @Test void samePolicySeparatesTurnsAndPreservesZeroReplansAndHiddenProgress() {
        var setting = strategy(policy().put("replans", 0).put("showProgress", false).put("steps", 1));
        var ctx = RuntimeContext.empty();
        var plan = new PlanTool(setting);
        var state = new Turn(null, setting);
        ctx.put(Turn.class, state);
        assertEquals(ToolResultState.ERROR, plan.callAsync(ToolCallParam.builder().runtimeContext(ctx)
                .input(Map.of("action","create","steps", List.of("one","two"))).build()).block().getState());
        var response = plan.callAsync(ToolCallParam.builder().runtimeContext(ctx)
                .input(Map.of("action","create","steps",List.of("one"))).build()).block();
        assertTrue(response.getOutput().get(0) instanceof io.agentscope.core.message.TextBlock t
                && t.getText().contains("\"visible\":false"));
        assertEquals(ToolResultState.ERROR, plan.callAsync(ToolCallParam.builder().runtimeContext(ctx)
                .input(Map.of("action","replan","steps",List.of("other"))).build()).block().getState());
        assertEquals(1,state.revision);
        var separate = new Turn(null, setting);
        assertEquals(0,separate.revision);
        assertFalse(separate.finished());
    }

    @Test void batchLimitAndUnauthorizedOrUnknownMemberFailBeforeAnySpawn() {
        var p = policy().put("collaboration","teams").put("review", false);
        p.withArray("allowTargets").add("first").add("second");
        var state = new Turn(null, strategy(p));
        var first = task("delegate", "first", "a");
        var second = task("delegate", "second", "b");
        assertThrows(IllegalStateException.class,
                () -> state.team.authorize(List.of(first, second), state));
        assertThrows(IllegalStateException.class,
                () -> state.team.authorize(List.of(task("delegate","foreign", "a")), state));
        assertThrows(IllegalStateException.class,
                () -> state.team.authorize(List.of(task("review","second","c")), state));
        assertThrows(IllegalStateException.class,
                () -> state.team.authorize(List.of(task("discuss","second","c")), state));
        assertEquals(1,state.team.authorize(List.of(first), state).size());
        assertThrows(IllegalStateException.class, () -> state.team.authorize(List.of(first),state));
    }

    private static ToolUseBlock task(String phase, String member, String id) {
        return new ToolUseBlock(id, "agent_spawn", Map.of("agent_id",member, "phase",phase,
                "task_id",id, "task","check"));
    }

    @Test void theRemainingTurnAllowanceNeverRaisesTheRootModelLimit() {
        var state = new Turn(null, strategy(policy().put("maxTokens",60)));
        assertEquals(50,state.options(null, true).getMaxTokens());
        state.account(new ModelCallEndEvent("child", new ChatUsage(10,15,0d)));
        assertEquals(35,state.options(null, true).getMaxTokens());
        assertThrows(IllegalStateException.class, () -> state.account(
                new ModelCallEndEvent("root", new ChatUsage(35,1,0d))));
    }

    @Test void deadlineInterruptsSynchronousConfirmationWithoutStartingTheTool() throws Exception {
        var turn = new Turn(null, new StrategyModel(NO_CALL, policy(), 1000, null));
        var released = new CountDownLatch(1);
        var toolStarted = new AtomicBoolean();
        var waiting = turn.guardedActing(() -> {
            try {
                new CountDownLatch(1).await(5, TimeUnit.SECONDS);
            } catch (InterruptedException timeout) {
                released.countDown();
            }
            return Flux.defer(() -> {
                toolStarted.set(true);
                return Flux.empty();
            });
        }).then().toFuture();
        var failure = assertThrows(ExecutionException.class, () -> waiting.get(4, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, failure.getCause());
        assertTrue(released.await(1, TimeUnit.SECONDS));
        assertFalse(toolStarted.get());
    }
}
