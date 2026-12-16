package io.agentscope.builder.web.catalog;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.builder.control.ControlPlaneClient.ManagedExecutionScope;
import io.agentscope.builder.control.SessionResolveResult;
import io.agentscope.builder.web.catalog.spec.AgentSpecCodec;
import io.agentscope.builder.web.catalog.spec.AgentSpecTypes.AgentToolset;
import io.agentscope.builder.web.coord.JdbcCoordinationStore;
import io.agentscope.builder.web.managed.*;
import io.agentscope.builder.web.managed.service.SessionEventLog;
import io.agentscope.builder.web.persistence.jpa.CoordHitlTicketEntity;
import io.agentscope.builder.web.persistence.jpa.CoordHitlTicketEntityRepository;
import io.agentscope.builder.web.toolbus.ToolConfirmationCoordinator;
import io.agentscope.builder.web.toolbus.ToolConfirmationCoordinator.DecisionResult;
import io.agentscope.builder.web.toolbus.ToolConfirmationMiddleware;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.*;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentstudio.agent.strategy.StrategyModel;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import reactor.core.publisher.Flux;

/**
 * Off-line Service integration. Only the models, control plane, event sink and JPA repository
 * are fixtures. The real coordinator, ticket transitions, policies, harness and child run together.
 */
public final class StrategyApproval {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHILD = "studio:" + "b".repeat(64);
    private static final String SESSION = "fixture-session";
    private static final String OWNER = "fixture-owner";
    private static final String TOOL_USE = "delegate-1";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private interface Controlled extends Model {
        @Override default String getModelName() { return "controlled"; }
    }

    private static Flux<ChatResponse> reply(ContentBlock block) {
        return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString()).content(List.of(block)).build());
    }

    private static Flux<ChatResponse> call(String name, String id, Map<String,Object> args) {
        return reply(ToolUseBlock.builder().name(name).id(id).input(args)
                .content(io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(args)).build());
    }

    private static JdbcCoordinationStore tickets() {
        var record = new AtomicReference<CoordHitlTicketEntity>();
        var repo = CoordHitlTicketEntityRepository.class;
        var memory = (CoordHitlTicketEntityRepository) Proxy.newProxyInstance(
                repo.getClassLoader(), new Class<?>[] {repo}, (proxy, method, args) -> {
                    if (method.getName().startsWith("find")) {
                        check(SESSION.equals(args[0]) && TOOL_USE.equals(args[1]), "wrong ticket");
                    }
                    return switch (method.getName()) {
                        case "findBySessionIdAndToolUseIdAndAgentTaskIdIsNull", "findPersonalForUpdate" ->
                                Optional.ofNullable(record.get());
                        case "findBySessionIdAndToolUseIdOrderByCreatedAtDesc" ->
                                Optional.ofNullable(record.get()).stream().toList();
                        case "save", "saveAndFlush" -> {
                            record.set((CoordHitlTicketEntity) args[0]);
                            yield args[0];
                        }
                        default -> throw new AssertionError(method.getName());
                    };
                });
        return new JdbcCoordinationStore(null, memory, null, null, null);
    }

    private static final class Log extends SessionEventLog {
        final CompletableFuture<Map<String,Object>> waiting = new CompletableFuture<>();
        final CompletableFuture<Map<String,Object>> resolved = new CompletableFuture<>();

        Log() { super(null, null, null, null, null, 1000); }

        @Override public SessionEventDto append(String session, String type, Map<String,Object> payload) {
            check(SESSION.equals(session) && "session.requires_action".equals(type)
                    && waiting.complete(payload), "unexpected confirmation");
            return null;
        }
        @Override public SessionEventDto appendIdempotent(String session, String type,
                Map<String,Object> payload, String id) {
            check(SESSION.equals(session) && "user.tool_confirmation".equals(type), "unexpected decision");
            resolved.complete(payload);
            return null;
        }
    }

    private static DataSessionService sessions(List<AgentToolset> tools) {
        var session = new ManagedSessionDto(SESSION, OWNER, "agent", OWNER, 1, "managed", null,
                null, null, List.of(), List.of(), List.of(), "running", null, 1, 1, null);
        return new DataSessionService(null, null, null, null) {
            @Override public ManagedSessionDto requireById(String id) {
                check(SESSION.equals(id), "unexpected session");
                return session;
            }
            @Override public SessionResolveResult resolve(String id) {
                return new SessionResolveResult(requireById(id), Map.of("name","main","tools",tools),
                        null, null, null, null, null, null, null, null, null);
            }
            @Override public ManagedSessionDto updateStatus(String owner, String id, String status,
                    Map<String,Object> reason, ManagedExecutionScope scope) {
                check(OWNER.equals(owner) && scope == null, "unexpected owner or task");
                return requireById(id);
            }
        };
    }

    private static String team() {
        var fixed = JSON.createObjectNode().put("schemaVersion","studio-fixed-team/1")
                .put("entryMemberKey","main").put("timeoutMs", 15000);
        var members = fixed.putArray("members");
        for (String key : List.of("main", "worker")) {
            var member = members.addObject().put("key",key);
            var targets = member.putArray("allowTargets");
            if (key.equals("main")) targets.add("worker");
            var def = member.putObject("definition").put("name",key).put("system",key)
                    .put("model",key.equals("main") ? "studio:" + "a".repeat(64) : CHILD).put("maxIters",8);
            def.putObject("definitionFiles");
            def.putArray("skills");
            def.putArray("mcpServers");
            def.putArray("tools");
        }
        return fixed.toString();
    }

    private static void exercise(String scenario) throws Exception {
        boolean allow = scenario.equals("approved");
        boolean expiry = scenario.equals("expired");
        boolean late = scenario.equals("late");
        var tools = JSON.readValue("""
                [{"type":"agent_toolset","defaultConfig":{"enabled":false,"permissionPolicy":{"type":"deny"}},
                "configs":[{"name":"agent_spawn","enabled":true,"permissionPolicy":{"type":"always_ask"}},
                           {"name":"studio_plan","enabled":true,"permissionPolicy":{"type":"always_allow"}}]}]
                """, new TypeReference<List<AgentToolset>>() {});
        var policy = JSON.readTree("""
                {"mode":"plan","collaboration":"teams","entryMemberKey":"main","allowTargets":["worker"],
                "steps":3,"replans":1,"maxTokens":"","replan":true,"showProgress":true,"shareProgress":true,
                "discussion":true,"review":true,"reassign":false,"parallelism":1,"rounds":2}
                """);
        var sessions = sessions(tools);
        var log = new Log();
        var coordinator = new ToolConfirmationCoordinator(log, sessions, tickets(), null, expiry ? 500 : 15000);
        var approval = new ToolConfirmationMiddleware(coordinator, sessions);
        var workers = new AtomicInteger();
        Controlled worker = (messages, schemas, options) -> {
            check(workers.incrementAndGet() == 1 && log.resolved.isDone() && allow, "unapproved child or replay");
            check(JSON.valueToTree(messages).toString().contains("Shared progress:"), "missing mapped task");
            return reply(TextBlock.builder().text("child-result").build());
        };
        ModelRegistry.register(CHILD, worker);
        var rounds = new AtomicInteger();
        Controlled leader = (messages, schemas, options) -> switch (rounds.getAndIncrement()) {
            case 0 -> call("studio_plan", "create", Map.of("action","create","steps",List.of("check")));
            case 1 -> call("agent_spawn", TOOL_USE, Map.of("task_id","one","phase","delegate",
                    "agent_id","worker","task","check data"));
            case 2 -> {
                var result = messages.stream().flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(r -> TOOL_USE.equals(r.getId())).findFirst().orElseThrow();
                check(allow ? JSON.valueToTree(result).toString().contains("child-result")
                        : result.getState() == ToolResultState.DENIED, "leader lost decision result");
                yield call("studio_plan","advance",Map.of("action","advance"));
            }
            case 3 -> reply(TextBlock.builder().text(allow ? "complete" : "not performed").build());
            default -> throw new AssertionError("unexpected extra model call");
        };
        var state = new InMemoryAgentStateStore();
        var work = Path.of(scenario).toAbsolutePath();
        var root = HarnessAgent.builder().name("main").model(new StrategyModel(leader, policy, late ? 1200 : 15000, null))
                .sysPrompt("controlled").maxIters(8).workspace(work).stateStore(state)
                .toolsConfig(AgentSpecCodec.toToolsConfig(tools,List.of()))
                .disableFilesystemTools().disableShellTool().disableMemoryTools().disableMemoryHooks()
                .disableDefaultWorkspaceSkills().permissionContext(PermissionContextState.builder()
                        .mode(PermissionMode.BYPASS).build()).middleware(approval);
        ServiceLoader.load(MiddlewareBase.class).forEach(root::middleware);
        ManagedTeamAssembler.configure(root, Map.of(ManagedTeamAssembler.FILE, team()), work, OWNER,
                SESSION, "instance", state, child -> {
                    child.middleware(approval);
                    ServiceLoader.load(MiddlewareBase.class).forEach(child::middleware);
                });
        try (var agent = root.build()) {
            var ctx = RuntimeContext.builder().userId(OWNER).sessionId(SESSION)
                    .put(ManagedSessionIdentity.class, new ManagedSessionIdentity(SESSION)).build();
            var input = Msg.builder().role(MsgRole.USER).textContent("verify").build();
            var run = CompletableFuture.supplyAsync(() -> agent.streamEvents(input, ctx)
                    .collectList().block(Duration.ofSeconds(20)));
            CompletableFuture.anyOf(log.waiting, run).get(10, TimeUnit.SECONDS);
            check(!run.isDone() && workers.get() == 0 && rounds.get() == 2, "did not pause at delegation");
            var pending = log.waiting.join();
            check("agent_spawn".equals(pending.get("toolName")) && TOOL_USE.equals(pending.get("toolUseId"))
                    && pending.get("inputPreview").toString().contains("Shared progress:"), "unmapped approval");
            if (late) {
                try {
                    run.get(4, TimeUnit.SECONDS);
                    throw new AssertionError("turn silently completed before the decision");
                } catch (ExecutionException error) {
                    Throwable cause = error;
                    while (cause.getCause() != null) cause = cause.getCause();
                    check(cause instanceof TimeoutException, "unexpected failure: " + cause);
                } finally {
                    // A stale callback can arrive before the session owner invalidates the ticket.
                    coordinator.resolvePersonal(SESSION,TOOL_USE,true,null);
                }
                check(workers.get() == 0 && rounds.get() == 2, "late approval resumed the turn");
                System.out.println("CHECK deadline leader=" + rounds + " child=" + workers);
                return;
            }
            if (!expiry) {
                String reason = allow ? null : "denied";
                check(coordinator.resolvePersonal(SESSION,TOOL_USE,allow,reason) == DecisionResult.RESOLVED,
                        "first decision");
                check(coordinator.resolvePersonal(SESSION,TOOL_USE,allow,reason) == DecisionResult.IDEMPOTENT,
                        "duplicate decision");
                check(coordinator.resolvePersonal(SESSION,TOOL_USE,!allow,null) == DecisionResult.CONFLICT,
                        "conflicting decision");
            }
            var events = run.get(10, TimeUnit.SECONDS);
            var decision = log.resolved.get(1,TimeUnit.SECONDS);
            check(decision.get("approvalId").equals(pending.get("approvalId")) &&
                    decision.get("status").equals(expiry ? "cancelled" : scenario), "wrong decision");
            check(rounds.get() == 4 && workers.get() == (allow ? 1 : 0), "unexpected call count");
            check(events.stream().anyMatch(e -> e instanceof AgentResultEvent r && r.getSource() == null
                    && (allow ? "complete" : "not performed").equals(r.getResult().getTextContent())),
                    "missing final result");
            long denied = events.stream().filter(e -> e instanceof ToolResultEndEvent t
                    && t.getState() == ToolResultState.DENIED).count();
            check(denied == 0, "recheck public denial event projection if upgrading AgentScope");
            System.out.println("CHECK " + scenario + " leader=" + rounds + " child=" + workers
                    + " deniedEvents=" + denied);
        }
    }

    public static void main(String[] args) throws Exception {
        for (String scenario : List.of("approved","rejected","expired","late")) exercise(scenario);
    }
}
