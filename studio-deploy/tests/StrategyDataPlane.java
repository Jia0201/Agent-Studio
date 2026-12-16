package io.agentscope.builder.web.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.builder.web.catalog.spec.AgentSpecCodec;
import io.agentscope.builder.web.catalog.spec.AgentSpecTypes.AgentToolset;
import io.agentscope.builder.web.managed.SessionEventMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

/**
 * Optional fixture consumer, compiled against the locked Service dataplane and its own dependencies.
 * Only accepts the synthetic, tool-free, two-member browser fixture via stdin. ModelProvider and
 * middleware are discovered as in the Service. No session database or shared service is started.
 */
public final class StrategyDataPlane {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        var compiled = JSON.readTree(System.in);
        var fixed = compiled.path("definitionFiles").path(ManagedTeamAssembler.FILE).asText();
        var team = JSON.readTree(fixed);
        if (team.path("members").size() != 2 || !team.path("entryMemberKey").asText().equals("main")
                || !compiled.path("mcpServers").isEmpty() || !compiled.path("skills").isEmpty())
            throw new IllegalArgumentException("Unexpected test team");
        for (JsonNode member : team.path("members")) {
            var def = member.path("definition");
            if (!def.path("model").asText().matches("studio:[a-f0-9]{64}")
                    || !def.path("mcpServers").isEmpty() || !def.path("skills").isEmpty()
                    || !def.path("definitionFiles").isEmpty())
                throw new IllegalArgumentException("Unexpected test resource");
        }
        if (!compiled.path("model").equals(team.at("/members/0/definition/model")))
            throw new IllegalArgumentException("Entry pin mismatch");
        var workspace = Path.of(".").toAbsolutePath().normalize();
        var state = new InMemoryAgentStateStore();
        List<AgentToolset> tools = JSON.convertValue(compiled.path("tools"), new TypeReference<>() {});
        var root = HarnessAgent.builder().name(compiled.path("name").asText())
                .model(compiled.path("model").asText()).sysPrompt(compiled.path("system").asText())
                .maxIters(compiled.path("maxIters").asInt()).workspace(workspace).stateStore(state)
                .toolsConfig(AgentSpecCodec.toToolsConfig(tools,List.of()))
                .disableFilesystemTools().disableShellTool().disableMemoryTools().disableMemoryHooks()
                .disableDefaultWorkspaceSkills().permissionContext(PermissionContextState.builder()
                        .mode(PermissionMode.BYPASS).build());
        ServiceLoader.load(MiddlewareBase.class).forEach(root::middleware);
        ManagedTeamAssembler.configure(root, Map.of(ManagedTeamAssembler.FILE, fixed),
                workspace, "fixture", "session", "entry", state,
                child -> ServiceLoader.load(MiddlewareBase.class).forEach(child::middleware));
        var mapper = new SessionEventMapper(JSON);
        var previews = new SessionEventMapper.PreviewIds();
        var receipts = JSON.createArrayNode();
        boolean summary = false;
        try (var agent = root.build()) {
            var ctx = RuntimeContext.builder().userId("fixture").sessionId("session").build();
            var events = agent.streamEvents(Msg.builder().role(MsgRole.USER).textContent("audit").build(),ctx)
                    .collectList().block(Duration.ofSeconds(75));
            for (var event : events) {
                if (event instanceof AgentResultEvent result && event.getSource() == null
                        && "leader summary".equals(result.getResult().getTextContent())) summary = true;
                mapper.map(event,previews).persisted().ifPresent(e -> {
                    if ("agent.tool_result".equals(e.type()) && "studio_plan".equals(e.payload().get("name")))
                        receipts.addObject().put("type",e.type()).set("payload",JSON.valueToTree(e.payload()));
                });
            }
        }
        if (!summary || receipts.size()!=2) throw new AssertionError("Missing plan receipts or leader summary");
        System.out.println("PLAN_RECEIPTS " + receipts);
    }
}
