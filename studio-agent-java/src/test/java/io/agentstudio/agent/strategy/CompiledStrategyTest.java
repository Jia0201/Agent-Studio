package io.agentstudio.agent.strategy;

import static io.agentstudio.agent.strategy.ExecutionMiddlewareTest.*;
import static org.junit.jupiter.api.Assertions.*;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.*;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentstudio.sandbox.worker.FixedTeamHarness;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

/** Accept only a non-secret strategy export, never a model pin or browser profile. */
class CompiledStrategyTest {
    @TempDir Path workspace;

    @Test @EnabledIfEnvironmentVariable(named = "STUDIO_FIXTURE_STRATEGY_INPUT", matches = ".+")
    void compiledTeamExecutesRealDelegationWithinPlan() throws Exception {
        var policy = JSON.readTree(Path.of(System.getenv("STUDIO_FIXTURE_STRATEGY_INPUT")).toFile());
        String target = policy.at("/allowTargets/0").asText();
        assertFalse(target.isBlank());
        var childCalls = new AtomicInteger();
        var modelCalls = new AtomicInteger();
        var model = new Model() {
            public String getModelName() {return "controlled"; }
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return switch (modelCalls.getAndIncrement()) {
                    case 0 -> tool("studio_plan", Map.of("action", "create", "steps", List.of("delegate")));
                    case 1 -> tool("agent_spawn", Map.of("phase", "delegate", "agent_id", target,
                            "task_id", "check", "task", "read"));
                    case 2 -> {
                        assertTrue(JSON.valueToTree(messages).toString().contains("child answer"));
                        yield tool("studio_plan", Map.of("action", "advance"));
                    }
                    default -> text("leader summary");
                };
            }
        };
        var delegate = new Model() {
            public String getModelName() {return "controlled worker";}
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                childCalls.incrementAndGet();
                return text("child answer");
            }
        };
        var root = HarnessAgent.builder()
                .model(new StrategyModel(model,policy,policy.path("timeoutSeconds").asLong(120)*1000,null))
                .stateStore(new InMemoryAgentStateStore()).sysPrompt("controlled")
                .maxIters(policy.path("maxIterations").asInt(8))
                .disableFilesystemTools().disableShellTool().disableMemoryTools().disableMemoryHooks()
                .disableDefaultWorkspaceSkills().permissionContext(PermissionContextState.builder()
                        .mode(PermissionMode.BYPASS).build());
        var members = List.of(new SubagentEntry(target, target, ctx -> ReActAgent.builder()
                .name(target).sysPrompt("controlled worker").model(delegate).build()));
        ServiceLoader.load(MiddlewareBase.class).forEach(root::middleware);
        try (var harness = new FixedTeamHarness(root, workspace, policy.path("entryMemberKey").asText(), members)) {
            var agent = harness.agent();
            var ctx = RuntimeContext.builder().userId("fixture").sessionId("fixture")
                    .put("agentscope.subagent.force_sync",true).build();
            var events = agent.streamEvents(Msg.builder().role(MsgRole.USER).textContent("check").build(),ctx)
                    .collectList().block(Duration.ofSeconds(20));
            assertEquals(1, childCalls.get());
            assertEquals(4, modelCalls.get());
            assertTrue(events.stream().anyMatch(e -> e instanceof ToolResultTextDeltaEvent result
                    && "studio_plan".equals(result.getToolCallName())
                    && result.getDelta().contains("\"completed\":1")));
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentResultEvent r && e.getSource()==null
                    && "leader summary".equals(r.getResult().getTextContent())));
        }
    }
}
