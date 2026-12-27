package io.agentstudio.agent.model;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.*;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.model.*;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.ModelPinClient;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.StreamListener;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolDefinition;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import reactor.core.publisher.Mono;

class PinnedEndpointTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "/custom/v3/generate";
    private static final String CREDENTIAL = "controlled-endpoint-fixture";
    private static final List<Msg> INPUT = List.of(
            Msg.builder().name("system").role(MsgRole.SYSTEM).textContent("guide").build(),
            Msg.builder().name("user").role(MsgRole.USER).textContent("ask").build());
    private static final List<ToolSchema> TOOLS = List.of(ToolSchema.builder()
            .name("lookup").description("test").parameters(Map.of("type", "object")).build());

    private record Reply(int status, String type, String body) {}
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<JsonNode> lookups = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private String endpoint;
    private String modelId;
    private PinnedModelResolver resolver;

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
    }

    @Test void nativeAndSessionProvidersHonorTheSameMemberPinBeforeDispatch() throws Exception {
        var nativeModel = model("openai-chat-full", false, 1);
        var code = "MODEL_RESPONSE_UNAVAILABLE_INPUT_TOKEN_LIMIT";
        Throwable error = assertThrows(RuntimeException.class, () -> invoke(nativeModel, INPUT, TOOLS));
        while (error.getCause() != null) error = error.getCause();
        assertEquals(code, error.getMessage());
        for (var kind : RuntimeKind.values()) {
            var config = resolver.resolveForSession(modelId, kind);
            assertEquals(1, config.extraParameters().get("studioMaxInputTokens"));
            assertEquals(200, config.maxTokens());
            var failure = assertThrows(ModelFailure.class, () -> SessionModelProxy.complete(
                    config, Set.of(endpoint), List.of(ChatMessage.user("ask")), List.of(), new SessionCall(), null));
            assertEquals(code, failure.code());
        }
        assertTrue(requests.isEmpty());
        assertTrue(paths.isEmpty());
    }

    private Model model(String protocol) throws Exception {
        return model(protocol, false);
    }

    private Model model(String protocol, boolean knowledge) throws Exception {
        return model(protocol, knowledge, null);
    }

    private Model model(String protocol, boolean knowledge, Integer maxInputTokens) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = "http://127.0.0.1:" + server.getAddress().getPort();
        endpoint = origin + PATH;
        var pin = JSON.createObjectNode().put("protocol", protocol).put("baseUrl", endpoint)
                .put("credentialRef", "platform-version").put("modelName", "controlled")
                .put("requestTimeoutMs", 5000);
        var parameters = pin.putObject("parameters").put("temperature", 0).put("top_p", .7).put("max_tokens", 200);
        if (!protocol.equals("openai-responses")) parameters.put("top_k", 19);
        if (maxInputTokens != null) pin.put("maxInputTokens", maxInputTokens);
        if (knowledge) pin.put("studioKnowledge", "a".repeat(64));
        pin.putObject("source").put("tenantId","t").put("workspaceId","s").put("userId","u")
                .put("providerId","p").put("providerRevision",1).put("credentialId","c")
                .put("credentialRevision",1).put("deploymentId","d").put("deploymentRevision",1);
        byte[] bytes = JSON.writeValueAsBytes(pin);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String base = "/internal/agent-models/" + digest;
        String token = "controlled-internal-resolver-test-only";
        server.createContext(base, exchange -> {
            try (exchange) {
                if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                var body = exchange.getRequestURI().getPath().endsWith("/pin") ? bytes :
                        JSON.writeValueAsBytes(Map.of("fingerprint", digest, "apiKey", CREDENTIAL));
                if (exchange.getRequestURI().getPath().equals(base + "/knowledge")
                        && exchange.getRequestMethod().equals("POST")) {
                    lookups.add(JSON.readTree(exchange.getRequestBody()));
                    body = JSON.writeValueAsBytes(Map.of("context", "来源 [1] 保修两年"));
                }
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange) {
                paths.add(exchange.getRequestURI().toString());
                var headers = exchange.getRequestHeaders();
                boolean authorized = "anthropic".equals(protocol)
                        ? List.of(CREDENTIAL).equals(headers.get("x-api-key"))
                                && List.of("2023-06-01").equals(headers.get("anthropic-version"))
                                && !headers.containsKey("Authorization")
                        : ("Bearer " + CREDENTIAL).equals(headers.getFirst("Authorization"));
                if (!authorized) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                requests.add(JSON.readTree(exchange.getRequestBody()));
                var reply = replies.remove();
                var bytesOut = reply.body.getBytes(UTF_8);
                if (reply.status == 307) exchange.getResponseHeaders().set("Location", origin + "/never");
                if (reply.status == 503) exchange.getResponseHeaders().set("Retry-After", "0");
                exchange.getResponseHeaders().set("Content-Type", reply.type);
                exchange.sendResponseHeaders(reply.status, bytesOut.length);
                exchange.getResponseBody().write(bytesOut);
            }
        });
        server.start();
        var env = Map.of("STUDIO_PLATFORM_RESOURCE_TOKEN",token, "STUDIO_PLATFORM_RESOURCE_URL",origin);
        modelId = "studio:" + digest;
        resolver = new PinnedModelResolver(Set.of(endpoint), env::get);
        return new PinnedModelProvider(Set.of(endpoint), env::get).create(modelId);
    }

    private static List<ChatResponse> invoke(Model model, List<Msg> input, List<ToolSchema> tools) {
        return model.stream(input, tools, null).collectList().block(Duration.ofSeconds(8));
    }

    private static List<String> parts(List<ChatResponse> events) {
        return events.stream().flatMap(e -> e.getContent().stream()).filter(TextBlock.class::isInstance)
                .map(e -> ((TextBlock) e).getText()).toList();
    }

    private void stream(String... events) {
        var body = new StringBuilder();
        for (String event : events) body.append("data: ").append(event).append("\n\n");
        replies.add(new Reply(200, "text/event-stream", body.toString()));
    }

    @Test void onlyCurrentUserTurnExpandsAtTheProviderBoundary() throws Exception {
        var model = model("openai-responses", true);
        stream("""
                {"type":"response.output_text.delta","delta":"两年 [1]"}""","""
                {"type":"response.completed","response":{"id":"result","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"两年 [1]"}]}]}}""");
        String old = "[[studio-kb:" + "b".repeat(64) + ":4]]\n上次问题";
        String question = "保修多久？";
        String current = "[[studio-kb:" + "c".repeat(64) + ":" + question.length() + "]]\n" + question;
        var messages = List.of(
                Msg.builder().name("system").role(MsgRole.SYSTEM).textContent("guide").build(),
                Msg.builder().name("user").role(MsgRole.USER).textContent(old).build(),
                Msg.builder().name("assistant").role(MsgRole.ASSISTANT).textContent("上次回答").build(),
                Msg.builder().name("user").role(MsgRole.USER).textContent(current).build());
        assertEquals(List.of("两年 [1]"), parts(invoke(model, messages, List.of())));
        assertEquals(1, lookups.size());
        assertEquals("c".repeat(64), lookups.get(0).path("turnId").asText());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(question.getBytes(UTF_8))),
                lookups.get(0).path("questionSha256").asText());
        var req = requests.get(0);
        assertFalse(req.toString().contains("[[studio-kb:"));
        assertEquals("上次问题", req.at("/input/1/content").asText());
        assertEquals(question + "\n\n来源 [1] 保修两年", req.at("/input/3/content").asText());
        assertEquals(current, messages.get(3).getTextContent());
    }

    @Test void subagentAndToolMessagesCannotExpandReferences() throws Exception {
        var body = JSON.createObjectNode();
        var messages = body.putArray("messages");
        String marker = "[[studio-kb:" + "a".repeat(64) + ":3]]\n";
        messages.addObject().put("role", "user").put("content", marker + "old");
        messages.addObject().put("role", "user").put("content", "now");
        messages.addObject().put("role", "tool").put("content", marker + "tool result");
        KnowledgeTransport.apply(body, new ModelPinClient(key -> null), "a".repeat(64));
        assertFalse(body.toString().contains("[[studio-kb:"));
        messages.addObject().put("role", "user").putArray("content").addObject()
                .put("type", "text").put("text", marker + "child");
        KnowledgeTransport.apply(body, new ModelPinClient(key -> null), null);
        assertEquals("child", body.at("/messages/3/content/0/text").asText());
    }

    @Test void streamedTextAndUsageReachOfficialModelOnce() throws Exception {
        var model = model("openai-responses");
        stream("""
                {"type":"response.output_text.delta","delta":"he"}""","""
                {"type":"response.output_text.delta","delta":"llo"}""","""
                {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"hello"}]}],"usage":{"input_tokens":12,"output_tokens":3,"input_tokens_details":{"cached_tokens":5},"output_tokens_details":{"reasoning_tokens":1}}}}""");
        var events = invoke(model, INPUT, List.of());
        assertEquals(List.of("he", "llo"), parts(events));
        var usage = events.get(events.size() - 1).getUsage();
        assertEquals(12, usage.getInputTokens());
        assertEquals(3, usage.getOutputTokens());
        assertEquals(5, usage.getCachedTokens());
        assertEquals(1, usage.getReasoningTokens());
        assertEquals(List.of(PATH), paths);
        var request = requests.get(0);
        assertFalse(request.has("messages") || request.has("max_tokens") || request.has("stream_options"));
        assertTrue(request.path("stream").asBoolean());
        assertFalse(request.path("store").asBoolean(true));
        assertEquals("guide", request.at("/input/0/content").asText());
        assertEquals("ask", request.at("/input/1/content").asText());
        assertEquals("controlled", request.path("model").asText());
        assertEquals(0, request.path("temperature").asDouble(-1));
        assertEquals(.7, request.path("top_p").asDouble());
        assertEquals(200, request.path("max_output_tokens").asInt());
    }

    @Test void toolRoundTripUsesCallIdAndHandlesJsonResponseOnStreamingRequest() throws Exception {
        var model = model("openai-responses");
        stream("""
                {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","name":"lookup","call_id":"call_1","arguments":""}}""","""
                {"type":"response.function_call_arguments.delta","output_index":0,"item_id":"fc_1","delta":"{\\"x\\":"}""","""
                {"type":"response.function_call_arguments.delta","output_index":0,"item_id":"fc_1","delta":"1}"}""","""
                {"type":"response.function_call_arguments.done","output_index":0,"item_id":"fc_1","arguments":"{\\"x\\":1}"}""","""
                {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[{"type":"function_call","id":"fc_1","call_id":"call_1","name":"lookup","arguments":"{\\"x\\":1}"}]}}""");
        var events = invoke(model, INPUT, TOOLS);
        assertEquals("lookup", requests.get(0).at("/tools/0/name").asText());
        assertEquals("object", requests.get(0).at("/tools/0/parameters/type").asText());
        var calls = events.stream().flatMap(e -> e.getContent().stream())
                .filter(ToolUseBlock.class::isInstance).map(ToolUseBlock.class::cast).toList();
        assertEquals(1, calls.size());
        var call = calls.get(0);
        assertEquals("call_1", call.getId());
        assertEquals("lookup", call.getName());
        assertEquals(1, call.getInput().get("x"));
        var next = new ArrayList<>(INPUT);
        next.add(Msg.builder().role(MsgRole.ASSISTANT).name("assistant").content(call).build());
        next.add(Msg.builder().role(MsgRole.TOOL).name("lookup").content(
                ToolResultBlock.text("found").withIdAndName(call.getId(),call.getName())).build());
        replies.add(new Reply(200, "application/json", """
                {"id":"resp_2","object":"response","status":"completed",
                "output":[{"type":"message","content":[{"type":"output_text","text":"answer"}]}]}"""));
        assertEquals(List.of("answer"), parts(invoke(model, next, TOOLS)));
        var request = requests.get(1);
        assertEquals("function_call", request.at("/input/2/type").asText());
        assertEquals("call_1", request.at("/input/2/call_id").asText());
        assertEquals("function_call_output", request.at("/input/3/type").asText());
        assertEquals("call_1", request.at("/input/3/call_id").asText());
        assertEquals("found", request.at("/input/3/output").asText());
        assertEquals(List.of(PATH, PATH), paths);
    }

    @Test void invalidOrIncompleteResponsesDoNotRestartOrRevealErrorBodies() throws Exception {
        var model = model("openai-responses");
        stream("{\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}", "[DONE]");
        stream("{\"type\":\"response.failed\",\"response\":{\"error\":\"private\"}}");
        stream("{\"type\":\"response.incomplete\"}");
        stream("{\"type\":\"error\",\"message\":\"private\"}");
        stream("{\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}");
        stream("{\"type\":\"response.completed\",\"response\":{\"status\":\"incomplete\"}}");
        stream("{\"malformed\":private}");
        replies.add(new Reply(500, "text/plain", "private"));
        replies.add(new Reply(307, "text/plain", "private"));
        int count = replies.size();
        for (int i = 0; i < count; i++) {
            var ex = assertThrows(RuntimeException.class, () -> invoke(model, INPUT, List.of()));
            for (Throwable t = ex; t != null; t = t.getCause()) {
                assertFalse(t.toString().contains("private") || t.toString().contains(CREDENTIAL));
            }
            assertEquals(i + 1, paths.size());
        }
    }

    @Test void diagnosticSeparatesProviderRejectionFromMalformedPayload() throws Exception {
        var model = model("openai-responses");
        replies.add(new Reply(403, "application/json", "{\"error\":\"private\"}"));
        stream("{malformed");
        for (String expected : List.of("HTTP_403", "JSON")) {
            Throwable failure = assertThrows(RuntimeException.class, () -> invoke(model, INPUT, TOOLS));
            while (failure.getCause() != null) failure = failure.getCause();
            assertEquals("MODEL_RESPONSE_UNAVAILABLE_" + expected, failure.getMessage());
        }
        assertEquals(2, paths.size());
    }

    @Test void rejectIncompleteOrUnauthorizedToolsBeforeTheyReachTheAgent() throws Exception {
        var model = model("openai-responses");
        var call = """
                {"type":"function_call","name":"lookup","call_id":"call_1","arguments":"{}"}""";
        for (var output : List.of(
                "{\"type\":\"reasoning\"}," + call,
                call + "," + call,
                call.replace("lookup", "unavailable"),
                call.replace("{}", "{"),
                call.replace("{}", "[]"))) {
            stream("{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":["
                    + output + "]}}");
            assertThrows(RuntimeException.class, () -> invoke(model, INPUT, TOOLS));
        }
        stream("""
                {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","call_id":"call_1","name":"lookup"}}""","""
                {"type":"response.completed","response":{"status":"completed","output":[]}}""");
        assertThrows(RuntimeException.class, () -> invoke(model, INPUT, TOOLS));
        assertEquals(6, paths.size());
    }

    @Test void chatFullKeepsThePinnedPathAndChatBody() throws Exception {
        var model = model("openai-chat-full");
        stream("""
                {"id":"chat_1","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""", "[DONE]");
        assertEquals(List.of("ok"), parts(invoke(model, INPUT, List.of())));
        assertEquals(List.of(PATH), paths);
        assertTrue(requests.get(0).has("messages"));
        assertEquals(19, requests.get(0).path("top_k").asInt(-1));
        assertFalse(requests.get(0).has("input"));
    }

    private static final String START = """
            {"type":"message_start","message":{"id":"msg_a","type":"message","role":"assistant",
            "content":[],"usage":{"input_tokens":11,"output_tokens":1}}}""".replace("\n", "");
    private static final String END_BLOCK = """
            {"type":"content_block_stop","index":0}""";
    private static final String STOP = """
            {"type":"message_stop"}""";
    private static final String TOOL = """
            {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t_1","name":"lookup","input":{}}}""";
    private static final String ARGUMENTS = """
            {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\\"id\\":0}"}}""";
    private static final String TOOL_END = """
            {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":6}}""";
    private static final String ANSWER = """
            {"type":"message","id":"msg_b","role":"assistant","stop_reason":"end_turn","content":[{"type":"text","text":"found"}]}""";
    private static final String TEXT = """
            {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""";
    private static final String TEXT_END = """
            {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}""";

    private static String delta(String text) {
        var frame = JSON.createObjectNode().put("type", "content_block_delta").put("index", 0);
        frame.putObject("delta").put("type", "text_delta").put("text", text);
        return frame.toString();
    }

    @Test void anthropicNativeToolRoundTripAndUsage() throws Exception {
        var model = model("anthropic");
        stream(START, TOOL, ARGUMENTS, END_BLOCK, TOOL_END, STOP);
        var events = invoke(model, INPUT, TOOLS);
        var usage = events.get(events.size() - 1).getUsage();
        assertEquals(11, usage.getInputTokens());
        assertEquals(6, usage.getOutputTokens());
        var calls = events.stream().flatMap(e -> e.getContent().stream())
                .filter(ToolUseBlock.class::isInstance).map(ToolUseBlock.class::cast).toList();
        assertEquals(1, calls.size());
        var call = calls.get(0);
        assertEquals("lookup", call.getName());
        assertEquals("t_1", call.getId());
        assertEquals(0, call.getInput().get("id"));
        var first = requests.get(0);
        assertEquals("guide", first.path("system").asText());
        assertEquals("user", first.at("/messages/0/role").asText());
        assertEquals("lookup", first.at("/tools/0/name").asText());
        assertEquals("object", first.at("/tools/0/input_schema/type").asText());
        assertEquals(200, first.path("max_tokens").asInt());
        assertEquals(0, first.path("temperature").asDouble(-1));
        assertEquals(19, first.path("top_k").asInt(-1));
        assertFalse(first.has("stream_options") || first.toString().contains(CREDENTIAL));
        var next = new ArrayList<>(INPUT);
        next.add(Msg.builder().role(MsgRole.ASSISTANT).name("assistant").content(call).build());
        next.add(Msg.builder().role(MsgRole.TOOL).name("lookup").content(
                ToolResultBlock.text("tool value").withIdAndName(call.getId(), call.getName())).build());
        replies.add(new Reply(200, "application/json", ANSWER));
        assertEquals(List.of("found"), parts(invoke(model, next, TOOLS)));
        var second = requests.get(1);
        assertEquals("tool_use", second.at("/messages/1/content/0/type").asText());
        assertEquals("t_1", second.at("/messages/1/content/0/id").asText());
        assertEquals("user", second.at("/messages/2/role").asText());
        assertEquals("t_1", second.at("/messages/2/content/0/tool_use_id").asText());
        assertEquals("tool value", second.at("/messages/2/content/0/content").asText());
        assertEquals(List.of(PATH, PATH), paths);
    }

    private static Toolkit lookupToolkit(AtomicInteger lookups) {
        var toolkit = new Toolkit();
        toolkit.registerAgentTool(new AgentTool() {
            @Override public String getName() { return "lookup"; }
            @Override public String getDescription() { return "Controlled local read"; }
            @Override public boolean isReadOnly() { return true; }
            @Override public Map<String, Object> getParameters() {
                return Map.of("type", "object", "properties", Map.of("id", Map.of("type", "integer")));
            }
            @Override public Mono<ToolResultBlock> callAsync(ToolCallParam input) {
                lookups.incrementAndGet();
                return Mono.just(ToolResultBlock.text("order-" + input.getInput().get("id")));
            }
        });
        return toolkit;
    }

    @Test void officialReActExecutesOnlyTheRequestedReadOnlyToolAndReceivesItsResult() throws Exception {
        var model = model("anthropic");
        var lookups = new AtomicInteger();
        var toolkit = lookupToolkit(lookups);
        stream(START, TOOL, ARGUMENTS, END_BLOCK, TOOL_END, STOP);
        stream(START, TEXT, delta("found"), END_BLOCK, TEXT_END, STOP);
        var agent = ReActAgent.builder().name("main").sysPrompt("test").maxIters(3)
                .model(model).toolkit(toolkit).build();
        var events = agent.streamEvents("look it up", RuntimeContext.empty())
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(1, lookups.get());
        assertEquals(List.of(PATH, PATH), paths);
        assertTrue(requests.get(1).path("messages").toString().contains("order-0"));
        assertTrue(events.stream().anyMatch(event -> event instanceof AgentResultEvent done
                && "found".equals(done.getResult().getTextContent())));
    }

    @Test void officialReActKeepsResponsesContinuationWithinItsOwnToolTurn() throws Exception {
        var model = model("openai-responses");
        var lookups = new AtomicInteger();
        var builder = ReActAgent.builder().name("main").sysPrompt("test").maxIters(3)
                .model(model).toolkit(lookupToolkit(lookups));
        ServiceLoader.load(io.agentscope.core.middleware.MiddlewareBase.class).forEach(builder::middleware);
        var agent = builder.build();
        String call = """
                {"type":"function_call","id":"fc_a","call_id":"call_a","name":"lookup","arguments":"{\\"id\\":0}"}""";
        String response = """
                {"type":"response.completed","response":{"id":"%s","status":"completed","output":[%s]}}""";
        String answer = """
                {"type":"message","content":[{"type":"output_text","text":"found"}]}""";
        String opaque = "synthetic-opaque-continuation";
        stream(response.formatted("r1", """
                {"type":"reasoning","id":"rs_a","summary":[],"encrypted_content":"%s"},"""
                .formatted(opaque) + call));
        stream(response.formatted("r2", answer));
        var session = RuntimeContext.builder().userId("controlled").sessionId("first").build();
        var events = agent.streamEvents("look it up", session).collectList().block(Duration.ofSeconds(10));
        assertTrue(events.stream().anyMatch(event -> event instanceof AgentResultEvent done
                && "found".equals(done.getResult().getTextContent())));
        assertTrue(events.stream().noneMatch(event -> event.toString().contains(opaque)
                || String.valueOf(event.getMetadata()).contains(opaque)));
        assertEquals(1, lookups.get());
        assertEquals(2, requests.size());
        assertEquals("reasoning.encrypted_content", requests.get(0).at("/include/0").asText());
        var items = requests.get(1).path("input");
        int i = items.size() - 3;
        assertEquals("reasoning", items.path(i).path("type").asText());
        assertEquals(opaque, items.path(i).path("encrypted_content").asText());
        assertEquals("function_call", items.path(i + 1).path("type").asText());
        assertEquals("call_a", items.path(i + 1).path("call_id").asText());
        assertEquals("function_call_output", items.path(i + 2).path("type").asText());
        assertEquals("call_a", items.path(i + 2).path("call_id").asText());
        assertTrue(items.path(i + 2).path("output").asText().contains("order-0"));

        // A later message includes the old call in history. A different session reuses its call id.
        stream(response.formatted("r3", answer));
        agent.streamEvents("next", session).collectList().block(Duration.ofSeconds(10));
        stream(response.formatted("r4", call));
        stream(response.formatted("r5", answer));
        agent.streamEvents("look again", RuntimeContext.builder().userId("controlled").sessionId("second").build())
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(5, requests.size());
        assertEquals(2, lookups.get());
        for (int index = 0; index < requests.size(); ++index)
            assertEquals(index == 1, requests.get(index).toString().contains(opaque));
    }

    @Test void responsesSessionStreamsVerifiedToolsAndMediaButSummariesStayNonStreaming() throws Exception {
        model("openai-responses");
        var pin = resolver.resolve(modelId, true);
        var transport = new SessionCall();
        var tools = List.of(new ToolDefinition("lookup", "test", JSON.readTree("{\"type\":\"object\"}")));
        var media = JSON.readTree("""
                [{"mimeType":"image/png","contentBase64":"cG5n"},{"mimeType":"application/pdf","name":"q.pdf","contentBase64":"cGRm"}]""");
        var deltas = new ArrayList<String>();
        var listener = new StreamListener() {
            @Override public void onTextDelta(String text) { deltas.add(text); }
        };
        stream("""
                {"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc","call_id":"c","name":"lookup","arguments":""}}""","""
                {"type":"response.function_call_arguments.delta","item_id":"fc","output_index":0,"delta":"{}"}""","""
                {"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","id":"fc","call_id":"c","name":"lookup","arguments":"{}"}]}}""");
        var result = SessionModelProxy.complete(pin, Set.of(endpoint), List.of(ChatMessage.user("ask")),
                tools, transport, listener, media);
        assertTrue(requests.get(0).path("stream").asBoolean());
        assertEquals("input_image", requests.get(0).at("/input/0/content/1/type").asText());
        assertEquals("input_file", requests.get(0).at("/input/0/content/2/type").asText());
        assertEquals("c", result.toolCalls().get(0).id());
        assertEquals("{}", result.toolCalls().get(0).argumentsJson());
        assertTrue(deltas.isEmpty());

        replies.add(new Reply(200, "application/json", """
                {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"summary"}]}]}"""));
        var summary = SessionModelProxy.complete(pin, Set.of(endpoint), List.of(ChatMessage.user("summarize")),
                List.of(), new SessionCall(), null);
        assertFalse(requests.get(1).path("stream").asBoolean(true));
        assertEquals("summary", summary.text());
        assertEquals(List.of(PATH, PATH), paths);
    }

    @Test void anthropicHarnessUsesSameHeadersEndpointToolsAndVerifiedAttachments() throws Exception {
        model("anthropic");
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(modelId));
        RuntimeModelConfig pin = resolver.resolve(modelId, true);
        var input = List.of(ChatMessage.system("guide"), ChatMessage.user("ask"));
        var tools = List.of(new ToolDefinition("lookup", "test", JSON.readTree("{\"type\":\"object\"}")));
        var media = JSON.readTree("""
                [{"mimeType":"image/png","contentBase64":"cG5n"},{"mimeType":"application/pdf","name":"q.pdf","contentBase64":"cGRm"}]""");
        stream(START, TOOL, ARGUMENTS, END_BLOCK, TOOL_END, STOP);
        var result = SessionModelProxy.complete(pin, Set.of(endpoint), input, tools, new SessionCall(), null, media);
        assertEquals(19, requests.get(0).path("top_k").asInt(-1));
        assertEquals("t_1", result.toolCalls().get(0).id());
        assertEquals("{\"id\":0}", result.toolCalls().get(0).argumentsJson());
        assertEquals("image", requests.get(0).at("/messages/0/content/1/type").asText());
        assertEquals("document", requests.get(0).at("/messages/0/content/2/type").asText());
        assertEquals("application/pdf", requests.get(0).at("/messages/0/content/2/source/media_type").asText());
        stream(START, TEXT, delta("你"), delta("好"), END_BLOCK, TEXT_END, STOP);
        var followup = new ArrayList<>(input);
        followup.add(ChatMessage.assistant("", result.toolCalls()));
        followup.add(ChatMessage.tool("t_1", "lookup", "done"));
        var answer = SessionModelProxy.complete(pin, Set.of(endpoint), followup, tools, new SessionCall(), null);
        assertEquals("你好", answer.text());
        assertEquals("done", requests.get(1).at("/messages/2/content/0/content").asText());
        assertEquals(List.of(PATH, PATH), paths);
    }

    @Test void anthropicIncompleteUnauthorizedAndUncertainCallsAreNeverReplayed() throws Exception {
        var model = model("anthropic");
        stream(START, TOOL, ARGUMENTS, END_BLOCK, TOOL_END);
        stream(START, TOOL.replace("lookup", "unknown"), ARGUMENTS, END_BLOCK, TOOL_END, STOP);
        stream(START, TOOL, ARGUMENTS.replace("0}", "0"), END_BLOCK, TOOL_END, STOP);
        stream(START, TOOL, ARGUMENTS, END_BLOCK, TEXT_END, STOP);
        stream(START, TEXT, delta(CREDENTIAL.substring(0, 5)), delta(CREDENTIAL.substring(5)), END_BLOCK, TEXT_END, STOP);
        stream(START, "{\"type\":\"error\",\"error\":{\"message\":\"private\"}}");
        stream(START, TEXT, delta("test"), END_BLOCK, "[DONE]");
        replies.add(new Reply(503, "text/plain", "private"));
        replies.add(new Reply(307, "text/plain", "private"));
        int count = replies.size();
        for (int i = 0; i < count; i++) {
            var ex = assertThrows(RuntimeException.class, () -> invoke(model, INPUT, TOOLS));
            for (Throwable t = ex; t != null; t = t.getCause())
                assertFalse(t.toString().contains("private") || t.toString().contains(CREDENTIAL));
            assertEquals(i + 1, paths.size());
        }
        var pin = resolver.resolve(modelId, true);
        stream(START, TOOL, ARGUMENTS, END_BLOCK, TOOL_END);
        replies.add(new Reply(503, "text/plain", "private"));
        for (int i = 1; i <= 2; i++) {
            assertThrows(java.io.IOException.class, () -> SessionModelProxy.complete(
                    pin, Set.of(endpoint), List.of(ChatMessage.user("ask")),
                    List.of(new ToolDefinition("lookup", "test", JSON.createObjectNode())),
                    new SessionCall(), null));
            assertEquals(count + i, paths.size());
        }
    }
}
