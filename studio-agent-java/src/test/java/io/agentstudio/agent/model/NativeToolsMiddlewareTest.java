package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.*;
import io.agentscope.core.tool.ToolCallParam;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import reactor.core.publisher.Flux;

class NativeToolsMiddlewareTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "loopback-controlled-fixture-identity-12345";
    private static final String SESSION = "native-session";
    private static final String GRANT = UUID.randomUUID().toString();
    private static final String RUN = UUID.randomUUID().toString();
    private static final String FILE = UUID.randomUUID().toString();
    private static final String INPUT = "[[studio-sandbox:" + GRANT + "]]\nAnalyse";
    private static final Duration WAIT = Duration.ofSeconds(12);
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final RuntimeContext ctx = RuntimeContext.builder().userId("owner").sessionId(SESSION).build();
    private HttpServer server;
    private NativeToolsMiddleware middleware;
    private volatile boolean reject, multiple, busy;

    @Test void aNewGrantAllowsSuccessiveScriptsWithoutSharingAuthorizationWithTheNextTurn() {
        multiple = true;
        var count = new AtomicInteger();
        var agent = agent((messages, tools, options) -> {
            int round = count.getAndIncrement();
            assertEquals(round < 3, tools.stream().anyMatch(t -> "studio_python".equals(t.getName())));
            return response(round < 2 ? tool("studio_python", Map.of("code","print(" + round + ")"))
                    : TextBlock.builder().text("done").build());
        });
        agent.streamEvents(INPUT, ctx).collectList().block(WAIT);
        agent.streamEvents("next", ctx).collectList().block(WAIT);
        assertEquals(4, count.get());
        assertEquals(3, requests.size());
        assertNotEquals(requests.get(1).get("operationId"), requests.get(2).get("operationId"));
    }

    @Test void confirmedCapacityDoesNotReplayOrPoisonTheTurn() {
        busy = true;
        var count = new AtomicInteger();
        var root = agent((messages, tools, options) -> {
            if (count.getAndIncrement() == 0) return response(tool("studio_python", Map.of("code", "print(1)")));
            assertFalse(tools.stream().anyMatch(t -> "studio_python".equals(t.getName())));
            return response(TextBlock.builder().text("busy").build());
        });
        root.streamEvents(INPUT, ctx).collectList().block(WAIT);
        assertEquals(2, count.get());
        assertEquals(2, requests.size());
    }

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/agent-models/native-tools", exchange -> {
            try (exchange) {
                if (!exchange.getRequestMethod().equals("POST")
                        || !("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                var request = JSON.readTree(exchange.getRequestBody());
                requests.add(request);
                ObjectNode body = JSON.createObjectNode();
                if ("open".equals(request.path("action").asText())) {
                    body.put("runId", RUN).put("fileAccess", true).put("python", true);
                    if (multiple) body.put("stepLimit",6).put("workspace",true);
                    var skills = body.putArray("skills");
                    skills.addObject().put("toolName", "analyse").put("description", "Analyse");
                    skills.addObject().put("toolName", "studio_skill_sample").put("description", "Orders")
                            .put("selectPath", true);
                    var items = body.putArray("attachments");
                    items.addObject().put("id", FILE).put("size", 1).put("sha256", "a".repeat(64)).put("name", "a.txt");
                    items.addObject().put("id", UUID.randomUUID().toString()).put("size", 1)
                            .put("sha256", "b".repeat(64)).put("name", "b.png");
                    body.putArray("media").addObject().put("name", "b.png").put("mimeType", "image/png")
                            .put("contentBase64", "Yg==");
                } else if (busy) {
                    body.put("error", "SKILL_EXECUTION_BUSY");
                } else if (reject) {
                    exchange.getResponseHeaders().set("Retry-After", "0");
                    exchange.sendResponseHeaders(503, -1);
                    return;
                } else body.putObject("result").put("output", "controlled answer");
                byte[] response = JSON.writeValueAsBytes(body);
                exchange.sendResponseHeaders(body.has("error") ? 503 : 200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        middleware = new NativeToolsMiddleware(Map.of("STUDIO_PLATFORM_RESOURCE_TOKEN", TOKEN,
                "STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1:" + server.getAddress().getPort())::get);
    }

    @AfterEach void stop() { server.stop(0); }

    private interface Script extends Model {
        @Override default String getModelName() { return "controlled"; }
    }

    private static ToolUseBlock tool(String name, Map<String, Object> args) {
        return ToolUseBlock.builder().name(name).id(UUID.randomUUID().toString()).input(args)
                .content(io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(args)).build();
    }

    private static Flux<ChatResponse> response(ContentBlock block) {
        return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString()).content(List.of(block)).build());
    }

    private ReActAgent agent(Script script) {
        return ReActAgent.builder().name("main").sysPrompt("controlled").model(script)
                .maxIters(8).middleware(middleware).build();
    }

    @Test void officialReactUsesAllToolTypesOnlyOnTheAdmittedTurn() {
        assertTrue(ServiceLoader.load(MiddlewareBase.class).stream().anyMatch(p -> p.type() == NativeToolsMiddleware.class));
        var count = new AtomicInteger();
        var agent = agent((messages, tools, options) -> Flux.deferContextual(context -> {
            var names = tools.stream().map(ToolSchema::getName).toList();
            var text = messages.stream().map(Msg::getTextContent).toList().toString();
            int round = count.getAndIncrement();
            assertFalse(text.contains(GRANT));
            assertFalse(text.contains("Yg=="));
            if (round < 5) {
                assertTrue(text.contains(FILE));
                assertEquals("Yg==", NativeToolsMiddleware.media(context).at("/0/contentBase64").textValue());
                assertEquals(round < 3, names.contains("studio_python"));
                assertTrue(names.containsAll(List.of("studio_read_text", "studio_write_text", "analyse")));
            } else {
                assertFalse(text.contains(FILE));
                assertNull(NativeToolsMiddleware.media(context));
                assertFalse(names.contains("studio_read_text") || names.contains("studio_python") || names.contains("analyse"));
            }
            return response(switch (round) {
                case 0 -> tool("studio_read_text", Map.of("id", FILE, "offset", 0));
                case 1 -> tool("studio_write_text", Map.of("name", "result.txt", "text", "ok"));
                case 2 -> tool("studio_python", Map.of("code", "print(1)"));
                case 3 -> tool("analyse", Map.of("input", Map.of("enabled", false)));
                default -> TextBlock.builder().text("done").build();
            });
        }));
        agent.streamEvents(INPUT, ctx).collectList().block(WAIT);
        assertNull(agent.getToolkit().getTool("studio_python"));
        agent.streamEvents("next", ctx).collectList().block(WAIT);
        assertEquals(6, count.get());
        assertEquals(5, requests.size());
        Set<UUID> operations = new HashSet<>();
        for (var request : requests) {
            assertEquals(SESSION, request.get("sessionId").textValue());
            assertEquals(GRANT, request.get("grantId").textValue());
            if ("open".equals(request.get("action").asText())) continue;
            assertEquals(RUN, request.get("runId").textValue());
            assertTrue(operations.add(UUID.fromString(request.get("operationId").textValue())));
        }
        assertEquals(4, operations.size());
        assertEquals(JSON.getNodeFactory().booleanNode(false), requests.get(4).at("/arguments/input/enabled"));
    }

    @Test void selectedSkillShowsDirectArgumentsAndWrapsOnlyTheCallback() {
        var root = agent((messages, tools, options) -> Flux.empty());
        var user = Msg.builder().role(MsgRole.USER).textContent(INPUT).build();
        middleware.onAgent(root, ctx, new AgentInput(List.of(user)), input -> {
            String name = "studio_skill_sample";
            var registered = root.getToolkit().getTool(name);
            assertEquals(List.of("path", "input"), registered.getParameters().get("required"));
            var turn = NativeToolTurn.current(root, ctx);
            for (var invalid : List.of(tool(name, Map.of("input", Map.of())),
                    tool(name, Map.of("path", "../outside.py", "input", Map.of())),
                    tool(name, Map.of("path", "scripts/test.py", "input", 3)),
                    tool(name, Map.of("path", "scripts/test.py", "input", Map.of(), "memberKey", "other")),
                    tool("analyse", Map.of("path", "scripts/test.py", "input", Map.of()))))
                assertThrows(SecurityException.class, () -> turn.checkCalls(List.of(invalid)));
            var call = tool(name, Map.of("path", "scripts/second.py", "input", Map.of("n", 2)));
            turn.checkCalls(List.of(call));
            var param = ToolCallParam.builder().agent(root).runtimeContext(ctx)
                    .toolUseBlock(call).input(call.getInput()).build();
            assertNotNull(registered.callAsync(param).block(WAIT));
            return Flux.empty();
        }).blockLast(WAIT);
        assertNull(root.getToolkit().getTool("studio_skill_sample"));
        assertEquals(2, requests.size());
        var args = requests.get(1).get("arguments");
        assertEquals(1, args.size());
        assertEquals("scripts/second.py", args.at("/input/path").textValue());
        assertEquals(2, args.at("/input/input/n").intValue());
    }

    @Test void cannotGrantFromEarlierMessagesOrInheritedChildContexts() {
        var root = agent((messages, tools, options) -> Flux.empty());
        var child = agent((messages, tools, options) -> Flux.empty());
        var user = Msg.builder().role(MsgRole.USER).textContent(INPUT).build();
        var assistant = Msg.builder().role(MsgRole.ASSISTANT).textContent(INPUT).build();
        middleware.onAgent(root, ctx, new AgentInput(List.of(user, assistant)), ignored -> {
            var inherited = RuntimeContext.builder(ctx).sessionId("child").build();
            assertThrows(SecurityException.class, () -> middleware.onAgent(child, inherited,
                    new AgentInput(List.of(user)), input -> Flux.empty()).blockLast(WAIT));
            return Flux.empty();
        }).blockLast(WAIT);
        assertTrue(requests.isEmpty());
        middleware.onAgent(root, ctx, new AgentInput(List.of(user)), input -> {
            assertEquals("Analyse", input.msgs().get(0).getTextContent());
            var tool = root.getToolkit().getTool("studio_python");
            var call = tool("studio_python", Map.of("code", "print(1)"));
            for (var attempt : List.of(ToolCallParam.builder().agent(child).runtimeContext(ctx),
                    ToolCallParam.builder().agent(root).runtimeContext(RuntimeContext.builder(ctx).sessionId("other").build()))) {
                var param = attempt.toolUseBlock(call).input(call.getInput()).build();
                assertThrows(SecurityException.class, () -> tool.callAsync(param).block(WAIT));
            }
            return Flux.empty();
        }).blockLast(WAIT);
        assertEquals(1, requests.size());
    }

    @Test void noAutomaticReplayAfterAmbiguousToolFailure() {
        reject = true;
        var root = agent((messages, tools, options) -> response(tool("studio_python", Map.of("code", "print(1)"))));
        assertThrows(IllegalStateException.class, () -> root.streamEvents(INPUT, ctx).collectList().block(WAIT));
        assertEquals(2, requests.size());
        assertEquals("invoke", requests.get(1).get("action").asText());
        assertNull(root.getToolkit().getTool("studio_python"));
    }
}
