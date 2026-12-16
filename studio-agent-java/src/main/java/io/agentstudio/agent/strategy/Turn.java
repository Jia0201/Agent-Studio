package io.agentstudio.agent.strategy;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.model.GenerateOptions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Call-scoped. The official child RuntimeContext inherits the same deadline and usage counter. */
final class Turn {
    final Agent owner;
    final StrategyModel policy;
    final TeamDispatch team;
    private final long deadline;
    private long tokens;
    volatile int revision, completed, total;

    Turn(Agent owner, StrategyModel policy) {
        this.owner = owner;
        this.policy = policy;
        team = policy.teams ? new TeamDispatch(policy) : null;
        deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(policy.timeoutMs);
    }

    boolean finished() {
        return revision != 0 && completed == total;
    }

    synchronized GenerateOptions options(GenerateOptions input, boolean root) {
        if (policy.tokenLimit == -1) return input;
        long left = policy.tokenLimit - tokens;
        if (left <= 0) throw new IllegalStateException("EXECUTION_TOKEN_LIMIT");
        if (root && policy.modelMaxTokens != null) left = Math.min(left, policy.modelMaxTokens);
        if (input != null && input.getMaxTokens() != null) left = Math.min(left, input.getMaxTokens());
        return GenerateOptions.mergeOptions(GenerateOptions.builder().maxTokens((int) left).build(), input);
    }

    synchronized void account(AgentEvent event) {
        if (policy.tokenLimit == -1 || !(event instanceof ModelCallEndEvent end)) return;
        var usage = end.getUsage();
        if (usage == null || usage.getTotalTokens() <= 0) {
            tokens = Long.MAX_VALUE;
            throw new IllegalStateException("EXECUTION_USAGE_UNAVAILABLE");
        }
        tokens += usage.getTotalTokens();
        if (tokens > policy.tokenLimit) throw new IllegalStateException("EXECUTION_TOKEN_LIMIT");
    }

    // Service 2.0.5 waits synchronously for a human decision inside next.apply().
    // Start the deadline before entering that call. Never subscribe to a tool publisher
    // returned after expiration, even if its confirmation ignored cancellation.
    Flux<AgentEvent> guardedActing(Supplier<Flux<AgentEvent>> action) {
        return guarded(() -> Mono.fromCallable(() -> deadline - System.nanoTime() <= 0
                        ? expired() : action.get())
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(authorized -> deadline - System.nanoTime() <= 0 ? expired() : authorized));
    }

    private static Flux<AgentEvent> expired() {
        return Flux.error(new TimeoutException("EXECUTION_DEADLINE_EXCEEDED"));
    }

    Flux<AgentEvent> guarded(Supplier<Flux<AgentEvent>> action) {
        return Flux.defer(() -> {
            if (deadline - System.nanoTime() <= 0) return expired();
            Supplier<Mono<Long>> timer = () ->
                    Mono.delay(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
            return action.get().timeout(timer.get(), ignored -> timer.get(), expired());
        });
    }
}
