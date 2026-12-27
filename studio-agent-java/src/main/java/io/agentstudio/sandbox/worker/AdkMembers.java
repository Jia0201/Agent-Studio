package io.agentstudio.sandbox.worker;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.events.Event;
import com.google.adk.tools.AgentTool;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Part;
import io.agentstudio.agent.runtime.support.NativeTeam;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/** AgentTool owns the temporary invocation. The member's own Runner restores its durable session. */
final class AdkMembers extends BaseTool {
    private final SessionConversation parent;
    private final NativeTeam.Member member;
    private final AtomicBoolean cancelled;

    AdkMembers(SessionConversation parent, NativeTeam.Member member, AtomicBoolean cancelled) {
        super(member.name(), member.description());
        this.parent = parent;
        this.member = member;
        this.cancelled = cancelled;
    }

    @Override public Optional<FunctionDeclaration> declaration() {
        var tool = parent.team().tools().stream().filter(t -> t.name().equals(member.name())).findFirst().orElseThrow();
        return Optional.of(FunctionDeclaration.builder().name(member.name()).description(tool.description())
                .parametersJsonSchema(SessionConversation.JSON.convertValue(tool.parametersSchema(), Map.class)).build());
    }

    @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext context) {
        var agent = new BaseAgent(member.name(), member.description(), List.of(), List.of(), List.of()) {
            @Override protected Flowable<Event> runAsyncImpl(InvocationContext invocation) {
                return Flowable.fromCallable(() -> {
                    if (cancelled.get()) throw new java.util.concurrent.CancellationException();
                    var output = parent.delegate(member.key());
                    var content = Content.builder().role("model").parts(Part.fromText(output)).build();
                    return Event.builder().invocationId(invocation.invocationId()).author(member.name())
                            .content(content).build();
                });
            }

            @Override protected Flowable<Event> runLiveImpl(InvocationContext invocation) {
                return Flowable.error(new UnsupportedOperationException("Live team delegation is unavailable"));
            }
        };
        return AgentTool.create(agent).runAsync(args, context);
    }
}
