package io.agentstudio.sandbox.worker;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/** A single controlled session. The Harness owns the history and supplies it to the model. */
final class HarnessConversation implements Conversation {
    private final HarnessAgent agent;
    private final String slot;
    private final Duration timeout;

    HarnessConversation(Path workspace, String slot, Function<List<String>, String> model)
            throws Exception {
        this(workspace, slot, new ControlledModel(model), null);
    }

    HarnessConversation(Path workspace, String slot, SessionConversation rpc) throws Exception {
        this(workspace, slot, new HarnessRpcModel(rpc), rpc);
    }

    private HarnessConversation(Path workspace, String slot, Model model, SessionConversation rpc)
            throws Exception {
        this.slot = slot;
        timeout = rpc == null ? Duration.ofSeconds(30) : Duration.ofMinutes(30);
        var builder = HarnessAgent.builder()
                .name("studio")
                .workspace(workspace)
                .model(model)
                .stateStore(new InMemoryAgentStateStore())
                .disableFilesystemTools()
                .disableShellTool()
                .disableWebTools()
                .disableToolsConfig()
                .disableSubagents()
                .disableDefaultWorkspaceSkills()
                .disableDynamicSkills()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableWorkspaceContext()
                .disableAtPathExpansion()
                .disableTranscript()
                .disableCompaction()
                .enableAgentTracingLog(false);
        if (rpc != null) builder.sysPrompt(rpc.prompt()).maxIters(rpc.maxIters()).maxRetries(1);
        agent = builder.build();
        // Harness 2.0.5 registers this tool whenever the workspace supplies a message bus.
        agent.getToolkit().removeTool("wait_async_results");
        if (rpc != null) {
            try {
                if (!agent.getToolkit().getToolNames().isEmpty()) throw new SecurityException();
                for (var tool : rpc.tools()) {
                    agent.getToolkit().registerTool(new HarnessRpcModel.ProxyTool(tool, rpc));
                }
            } catch (RuntimeException rejected) {
                agent.close();
                throw rejected;
            }
        }
    }

    @Override
    public String turn(String input) {
        var context = RuntimeContext.builder().userId("studio").sessionId(slot).build();
        return agent.call(input, context).blockOptional(timeout)
                .orElseThrow().getTextContent();
    }

    @Override
    public void close() {
        agent.close();
    }

    private record ControlledModel(Function<List<String>, String> reply) implements Model {
        @Override
        public String getModelName() {
            return "studio-controlled";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (tools != null && !tools.isEmpty()) {
                throw new IllegalStateException("Controlled session must not expose tools");
            }
            var turns = messages.stream().filter(msg -> msg.getRole() == MsgRole.USER)
                    .map(Msg::getTextContent).toList();
            var text = TextBlock.builder().text(reply.apply(turns)).build();
            return Flux.just(ChatResponse.builder().content(List.of(text)).finishReason("stop").build());
        }
    }
}
