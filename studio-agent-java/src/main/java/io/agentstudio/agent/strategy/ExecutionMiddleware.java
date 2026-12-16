package io.agentstudio.agent.strategy;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ToolSchema;
import java.util.ArrayList;
import java.util.Set;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/** Guardrails for AgentScope's own ReAct calls. Does not call the model or dispatch tools itself. */
public final class ExecutionMiddleware implements MiddlewareBase {
    @Override public int order() { return 100; }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        if (!(agent instanceof ReActAgent react) || !(react.getModel() instanceof StrategyModel policy))
            return next.apply(input);
        return Flux.defer(() -> {
            if (policy.teams && !Boolean.TRUE.equals(ctx.get("agentscope.subagent.force_sync")))
                return Flux.error(new IllegalStateException("FIXED_TEAM_MIDDLEWARE_MISSING"));
            if (policy.plan) {
                var toolkit = react.getToolkit();
                synchronized (toolkit) {
                    var existing = toolkit.getTool(PlanTool.NAME);
                    if (existing == null) toolkit.registerAgentTool(new PlanTool(policy));
                    else if (!(existing instanceof PlanTool))
                        return Flux.error(new IllegalStateException("PLAN_TOOL_NAME_CONFLICT"));
                }
            }
            Turn turn = new Turn(agent, policy);
            ctx.put(Turn.class, turn);
            return next.apply(input).doOnNext(event -> {
                if (event instanceof AgentResultEvent result && event.getSource() == null
                        && policy.plan && !turn.finished()) {
                    GenerateReason reason = result.getResult().getGenerateReason();
                    if (reason == null || !Set.of(GenerateReason.PERMISSION_ASKING,
                            GenerateReason.TOOL_SUSPENDED, GenerateReason.INTERRUPTED).contains(reason))
                        throw new IllegalStateException("EXECUTION_PLAN_INCOMPLETE");
                }
            }).doFinally(signal -> ctx.put(Turn.class, null));
        });
    }

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        var turn = ctx.get(Turn.class);
        if (turn == null) return next.apply(input);
        return turn.guarded(() -> {
            var model = input.model();
            var tools = input.tools();
            boolean root = turn.owner == agent;
            if (root) {
                if (model != turn.policy) throw new IllegalStateException("STRATEGY_MODEL_CHANGED");
                model = turn.policy.delegate;
                var selected = new ArrayList<ToolSchema>();
                for (var tool : tools) {
                    if (turn.policy.plan && (turn.finished()
                            || turn.revision == 0 && !PlanTool.NAME.equals(tool.getName()))) continue;
                    selected.add(turn.team != null && TeamDispatch.NAME.equals(tool.getName())
                            ? turn.team.schema(tool) : tool);
                }
                tools = selected;
            }
            return next.apply(new ModelCallInput(input.messages(), tools,
                    turn.options(input.options(), root), model)).doOnNext(turn::account);
        });
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        var turn = ctx.get(Turn.class);
        if (turn == null) return next.apply(input);
        return turn.guardedActing(() -> {
            if (turn.owner != agent) return next.apply(input);
            var calls = input.toolCalls();
            if (turn.policy.plan) {
                boolean change = calls.stream().anyMatch(c -> PlanTool.NAME.equals(c.getName()));
                if (turn.finished() || (turn.revision == 0 && !change) || (change && calls.size() != 1))
                    throw new IllegalStateException("PLAN_STEP_REQUIRED");
            }
            if (turn.team == null) return next.apply(input);
            return next.apply(new ActingInput(turn.team.authorize(calls, turn))).doOnNext(turn.team::observe);
        });
    }
}
