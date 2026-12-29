package io.agentstudio.agent.strategy;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.*;
import io.agentscope.core.permission.*;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentstudio.sandbox.worker.FixedTeamHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class ExecutionMiddlewareTest {
    @TempDir Path workspace;
    static final ObjectMapper JSON = new ObjectMapper();

    static ObjectNode policy() {
        var p = JSON.createObjectNode()
                .put("mode", "plan").put("collaboration", "single").put("entryMemberKey", "main")
                .put("maxTokens", "").put("timeoutSeconds", "").put("maxIterations", "")
                .put("steps", 3).put("replans", 1).put("replan", true).put("leader", "")
                .put("showProgress", true).put("shareProgress", true).put("discussion", true)
                .put("review", true).put("reassign", false).put("parallelism", 1).put("rounds", 2);
        p.putArray("allowTargets");
        return p;
    }

    private interface Script extends Model {
        @Override default String getModelName() { return "controlled"; }
    }

    static Flux<ChatResponse> reply(ContentBlock block) {
        return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString()).content(List.of(block)).build());
    }

    static Flux<ChatResponse> tool(String name, Map<String,Object> args) {
        return reply(ToolUseBlock.builder().name(name).id(UUID.randomUUID().toString()).input(args)
                .content(io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(args)).build());
    }

    static Flux<ChatResponse> text(String text) { return reply(TextBlock.builder().text(text).build()); }

    private static List<AgentEvent> run(Model model) {
        var builder = ReActAgent.builder().name("main").sysPrompt("controlled").maxIters(8).model(model);
        ServiceLoader.load(MiddlewareBase.class).forEach(builder::middleware);
        return builder.build().streamEvents("run", RuntimeContext.empty()).collectList().block(Duration.ofSeconds(10));
    }

    @Test void officialReactCreatesReplansAndFinishesThroughDiscoveredTool() {
        var calls = new AtomicInteger();
        Script delegate = (messages, tools, options) -> switch (calls.getAndIncrement()) {
            case 0 -> {
                assertEquals(List.of("studio_plan"), tools.stream().map(ToolSchema::getName).toList());
                yield tool("studio_plan", Map.of("action", "create", "steps", List.of("read", "answer")));
            }
            case 1 -> tool("studio_plan", Map.of("action", "advance"));
            case 2 -> tool("studio_plan", Map.of("action", "replan", "steps", List.of("verify")));
            case 3 -> tool("studio_plan", Map.of("action", "advance"));
            default -> text("verified");
        };
        var events = run(new StrategyModel(delegate, policy(), 15000, null));
        assertEquals(5, calls.get());
        assertTrue(events.stream().anyMatch(e -> e instanceof ToolResultTextDeltaEvent t
                && t.getDelta().contains("\"revision\":2") && t.getDelta().contains("\"completed\":2")));
        assertTrue(events.stream().anyMatch(e -> e instanceof AgentResultEvent r
                && r.getResult().getTextContent().equals("verified")));
    }

    @Test void missingPlanOrBudgetNeverBecomesSuccess() {
        var calls = new AtomicInteger();
        Script delegate = (messages, tools, options) -> {
            calls.incrementAndGet();
            return text("premature");
        };
        assertThrows(RuntimeException.class, () -> run(new StrategyModel(delegate, policy(), 10000, null)));
        assertEquals(1, calls.get());
        assertThrows(RuntimeException.class, () -> run(new StrategyModel(delegate,
                policy().put("mode", "react").put("maxTokens", 0), 10000, null)));
        assertEquals(1, calls.get());
        assertThrows(RuntimeException.class, () -> run(new StrategyModel(delegate,
                policy().put("mode", "react").put("maxTokens", 100), 10000, null)));
        assertEquals(2, calls.get());
    }

    @Test void fixedTeamExcludesWorkspaceAndBuiltInAgentsAndRejectsDuplicates() throws Exception {
        Files.createDirectories(workspace.resolve("subagents"));
        Files.writeString(workspace.resolve("subagents/untrusted.md"), "---\ndescription: Untrusted\n---\nUntrusted");
        var member = new SubagentEntry("allowed", "Allowed", context -> { throw new AssertionError(); });
        assertThrows(IllegalArgumentException.class, () ->
                new FixedTeamHarness(HarnessAgent.builder(), workspace, "main", List.of(member, member)));
        Script model = (messages, tools, options) -> text("ok");
        var root = HarnessAgent.builder().model(model).stateStore(new InMemoryAgentStateStore())
                .disableDefaultWorkspaceSkills().disableMemoryHooks();
        try (var harness = new FixedTeamHarness(root, workspace, "main", List.of(member))) {
            var registries = harness.agent().getDelegate().getMiddlewares().stream()
                    .filter(SubagentsMiddleware.class::isInstance).map(SubagentsMiddleware.class::cast)
                    .map(m -> m.getAgentManager().getAgentFactories().keySet()).toList();
            assertEquals(List.of(Set.of("allowed")), registries);
            assertFalse(harness.agent().getToolkit().getToolNames().contains("agent_generate"));
        }
    }

    @Test void officialHarnessLeaderDelegatesDiscussesAndReviewsRealMemberResults() throws Exception {
        var p = policy().put("mode","react").put("collaboration","teams");
        p.withArray("allowTargets").add("research").add("review").add("unused");
        var calls = new AtomicInteger();
        Script delegate = (messages, tools, options) -> switch (calls.getAndIncrement()) {
            case 0 -> tool("agent_spawn", Map.of("phase","delegate", "agent_id","research",
                    "task_id","first", "task","lookup"));
            case 1 -> tool("agent_spawn", Map.of("phase","discuss", "agent_id","review",
                    "task_id","second", "task","challenge", "source_task","first"));
            case 2 -> tool("agent_spawn", Map.of("phase","review", "agent_id","research",
                    "task_id","third", "task","audit", "source_task","second"));
            default -> {
                assertTrue(JSON.valueToTree(messages).toString().contains("audited"));
                yield text("leader final");
            }
        };
        var workers = new AtomicInteger();
        Script worker = (messages, tools, options) -> {
            String sent = JSON.valueToTree(messages).toString();
            assertTrue(sent.contains("Shared progress:"));
            return switch (workers.getAndIncrement()) {
                case 0 -> text("collected");
                case 1 -> { assertTrue(sent.contains("collected")); yield text("challenged"); }
                default -> { assertTrue(sent.contains("challenged")); yield text("audited"); }
            };
        };
        var root = HarnessAgent.builder().model(new StrategyModel(delegate, p, 15000, null))
                .stateStore(new InMemoryAgentStateStore()).sysPrompt("controlled")
                .disableFilesystemTools().disableShellTool().disableMemoryTools().disableMemoryHooks()
                .disableDefaultWorkspaceSkills()
                .permissionContext(PermissionContextState.builder().mode(PermissionMode.BYPASS).build());
        ServiceLoader.load(MiddlewareBase.class).forEach(root::middleware);
        List<SubagentEntry> members = new ArrayList<>();
        for (String key : List.of("research", "review", "unused"))
            members.add(new SubagentEntry(key,key, ctx -> {
                if ("unused".equals(key)) throw new IllegalStateException("Unexpected member dispatch");
                return ReActAgent.builder().name(key).sysPrompt(key).model(worker)
                        .middleware(new ExecutionMiddleware()).build();
            }));
        try (var harness = new FixedTeamHarness(root, workspace, "main", members)) {
            var agent = harness.agent();
            var ctx = RuntimeContext.builder().userId("fixture").sessionId("fixture")
                    .put("agentscope.subagent.force_sync", true).build();
            var events = agent.streamEvents(Msg.builder().role(MsgRole.USER).textContent("check").build(),ctx)
                    .collectList().block(Duration.ofSeconds(20));
            assertEquals(3, workers.get());
            assertEquals(4, calls.get());
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentResultEvent r
                    && e.getSource() == null && "leader final".equals(r.getResult().getTextContent())));
        }
    }
}
