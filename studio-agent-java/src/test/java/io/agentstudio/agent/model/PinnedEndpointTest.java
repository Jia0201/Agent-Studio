package io.agentstudio.agent.model;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;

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

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
    }

    private Model model(String protocol) throws Exception {
        return model(protocol, false);
    }

    private Model model(String protocol, boolean knowledge) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var origin = "http://127.0.0.1:" + server.getAddress().getPort();
        var endpoint = origin + PATH;
        var pin = JSON.createObjectNode().put("protocol", protocol).put("baseUrl", endpoint)
                .put("credentialRef", "platform-version").put("modelName", "controlled")
                .put("requestTimeoutMs", 5000);
        pin.putObject("parameters").put("temperature", 0).put("top_p", .7).put("max_tokens", 200);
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
                if (!("Bearer " + CREDENTIAL).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                requests.add(JSON.readTree(exchange.getRequestBody()));
                var reply = replies.remove();
                var bytesOut = reply.body.getBytes(UTF_8);
                if (reply.status == 307) exchange.getResponseHeaders().set("Location", origin + "/never");
                exchange.getResponseHeaders().set("Content-Type", reply.type);
                exchange.sendResponseHeaders(reply.status, bytesOut.length);
                exchange.getResponseBody().write(bytesOut);
            }
        });
        server.start();
        var env = Map.of("STUDIO_PLATFORM_RESOURCE_TOKEN",token, "STUDIO_PLATFORM_RESOURCE_URL",origin);
        return new PinnedModelProvider(Set.of(endpoint), env::get).create("studio:" + digest);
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
        assertFalse(requests.get(0).has("input"));
    }
}
