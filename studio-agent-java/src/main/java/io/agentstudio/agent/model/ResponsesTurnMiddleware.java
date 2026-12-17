package io.agentstudio.agent.model;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/** A new scope for each root or child subscription, including concurrent calls on the same model. */
public final class ResponsesTurnMiddleware implements MiddlewareBase {
    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext context, AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            var turn = new ResponsesTurn();
            return next.apply(input).contextWrite(c -> c.put(ResponsesTurn.class, turn))
                    .doFinally(signal -> turn.clear());
        });
    }
}
