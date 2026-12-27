package io.agentstudio.sandbox.worker;

import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentstudio.agent.runtime.support.NativeTeam;
import java.util.List;
import java.util.concurrent.CancellationException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** A reusable native member handle. The child Harness and its grants belong to the current invocation. */
final class HarnessMember extends AgentBase {
    private final SessionConversation parent;

    private HarnessMember(NativeTeam.Member member, SessionConversation parent) {
        super(member.key(), member.description());
        this.parent = parent;
    }

    static SubagentEntry entry(NativeTeam.Member member, SessionConversation parent, String user, String session) {
        var declaration = SubagentDeclaration.builder().name(member.key()).description(member.description())
                .persistSession(true).build();
        return new SubagentEntry(member.key(), member.description(), ctx -> {
            if (ctx == null || !user.equals(ctx.getUserId()) || !session.equals(ctx.getSessionId()))
                throw new SecurityException();
            return new HarnessMember(member, parent);
        }, declaration);
    }

    @Override protected Mono<Msg> doCall(List<Msg> messages) {
        // agent_spawn may create a throwaway factory instance even when it reuses a
        // previous one. Consume the grant at call time, never during construction.
        return Mono.fromCallable(() -> Msg.builder().name(getName()).role(MsgRole.ASSISTANT)
                .textContent(parent.delegate(getName())).build()).subscribeOn(Schedulers.boundedElastic());
    }

    @Override protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... args) {
        return Mono.error(new CancellationException());
    }
}
