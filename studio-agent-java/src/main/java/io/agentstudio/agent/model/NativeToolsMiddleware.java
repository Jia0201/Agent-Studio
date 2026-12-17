package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;
import reactor.core.publisher.Flux;
import reactor.util.context.ContextView;

/** Only the admitted root input may open a grant. Never scan model history or tool output for IDs. */
public final class NativeToolsMiddleware implements MiddlewareBase {
    private static final String PREFIX = "[[studio-sandbox:";
    private static final Pattern HEADER = Pattern.compile("^" + Pattern.quote(PREFIX)
            + "([a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})]]\n");
    private final NativeToolsClient client;

    public NativeToolsMiddleware() { this(System::getenv); }

    NativeToolsMiddleware(Function<String, String> environment) {
        client = new NativeToolsClient(environment);
    }

    // Wrap execution strategy filtering so a plan's first round can still restrict tools to studio_plan.
    @Override public int order() { return 101; }

    // Propagate media only on this model publisher, never via a cached model, prompt or checkpoint.
    static JsonNode media(ContextView context) {
        return context.getOrDefault(NativeToolsMiddleware.class, null);
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        return Flux.defer(() -> {
            List<Msg> messages = input.msgs();
            Msg current = messages.isEmpty() ? null : messages.get(messages.size() - 1);
            String text = current != null && current.getRole() == MsgRole.USER
                    && current.getContent().size() == 1 && current.getContent().get(0) instanceof TextBlock block
                    ? block.getText() : "";
            boolean marked = text.startsWith(PREFIX);
            // Harness children inherit the parent's typed context, including unprivileged turns.
            if (ctx == null || !(agent instanceof ReActAgent root) || ctx.get(NativeToolTurn.class) != null) {
                return marked ? Flux.error(new SecurityException("NATIVE_TOOL_ROOT_REQUIRED")) : next.apply(input);
            }
            if (!marked) return run(new NativeToolTurn(root, ctx), input, next);
            var header = HEADER.matcher(text);
            if (!header.find() || ctx.getSessionId() == null || ctx.getSessionId().isBlank())
                return Flux.error(new SecurityException("NATIVE_TOOL_SCOPE_INVALID"));
            var cleaned = new ArrayList<>(messages);
            cleaned.set(messages.size() - 1, current.withContent(
                    List.of(TextBlock.builder().text(text.substring(header.end())).build())));
            String grant = header.group(1);
            return client.open(ctx.getSessionId(), grant).flatMapMany(response -> {
                var turn = new NativeToolTurn(root, ctx);
                turn.configure(client, grant, response);
                return run(turn, new AgentInput(cleaned), next);
            });
        });
    }

    private static Flux<AgentEvent> run(NativeToolTurn turn, AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        return Flux.using(() -> turn, active -> {
            active.register();
            return next.apply(input);
        }, NativeToolTurn::close);
    }

    @Override
    public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        var turn = NativeToolTurn.current(agent, ctx);
        var forwarded = turn == null ? input : turn.prepare(input);
        return next.apply(forwarded).contextWrite(context -> turn == null || turn.media == null
                ? context.delete(NativeToolsMiddleware.class) : context.put(NativeToolsMiddleware.class, turn.media));
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        var turn = NativeToolTurn.current(agent, ctx);
        if (turn != null) turn.checkCalls(input.toolCalls());
        return next.apply(input);
    }
}
