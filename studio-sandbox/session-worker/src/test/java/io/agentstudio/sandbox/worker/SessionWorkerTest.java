package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionWorker.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolDefinition;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SessionWorkerTest {
    @TempDir Path root;
    private ObjectNode first;
    private ObjectNode reply;
    private ObjectNode tool;
    private ObjectNode toolResult;
    private ObjectNode invalid;

    @BeforeEach
    void fixture() throws Exception {
        try (var input = getClass().getResourceAsStream("/session-sandbox.json")) {
            var samples = JSON.readTree(input);
            first = (ObjectNode) samples.get(0).get("frame");
            reply = (ObjectNode) samples.get(2).get("frame");
            tool = (ObjectNode) samples.get(3).get("frame");
            toolResult = (ObjectNode) samples.get(4).get("frame");
            invalid = (ObjectNode) samples.get(7).get("frame");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"agentscope", "pi", "google-adk"})
    void nativeToolRoundTripAndSecondTurnUseTheSameHistory(String runtime) throws Exception {
        first.put("runtime", runtime);
        String name = "load_skill_through_path";
        var request = call(name);
        String secondId = "b".repeat(32);
        var second = first.deepCopy().put("id", secondId).put("text", "next");
        second.remove("init");
        var result = exchange(false, first, request, toolResult, reply, second, reply.deepCopy().put("id", secondId));
        assertEquals(List.of("model", "tool", "model", "done", "model", "done"),
                result.stream().map(frame -> frame.path("op").asText()).toList());
        assertEquals(name, result.get(1).path("name").asText());
        assertEquals("sample", result.get(1).at("/arguments/q").asText());
        JsonNode history = result.get(4).path("messages");
        assertEquals(List.of("system", "user", "assistant", "tool", "assistant", "user"),
                history.findValuesAsText("role"));
        assertEquals("hi", history.at("/1/content").asText());
        assertEquals("next", history.at("/5/content").asText());
        assertEquals("id1", history.at("/2/toolCalls/0/id").asText());
        assertEquals("id1", history.at("/3/toolCallId").asText());
        assertTrue(history.at("/3/content").asText().contains("result"));
        assertEquals("ok", history.at("/4/content").asText());
        assertEquals(secondId, result.get(5).path("id").asText());
        assertEquals("ok", result.get(5).path("output").asText());
    }

    @Test
    void rejectsReplayedTurnMissingInitRuntimeChangeAndUnexpectedFields() throws Exception {
        var next = first.deepCopy();
        next.remove("init");
        for (var bad : List.of(next, invalid, first.deepCopy().put("endpoint", "forbidden"))) {
            assertEquals("failed", exchange(true, bad).get(0).path("op").asText());
        }
        for (var bad : List.of(next, first.deepCopy().put("id", "b".repeat(32)),
                next.deepCopy().put("runtime", "agentscope").put("id", "b".repeat(32)))) {
            var frames = exchange(true, first, reply, bad);
            assertEquals(List.of("model", "done", "failed"),
                    frames.stream().map(frame -> frame.path("op").asText()).toList());
        }
    }

    @Test
    void rejectsUnknownToolsBeforeDispatchAndDropsUnexpectedFields() throws Exception {
        var unauthorized = call("lookup");
        ((ObjectNode) unauthorized.at("/value/toolCalls/0")).put("name", "unlisted");
        String marker = UUID.randomUUID().toString();
        for (var bad : List.of(unauthorized, reply.deepCopy().put("id", "9".repeat(32)),
                reply.deepCopy().put("headers", marker), toolResult)) {
            var frames = exchange(true, first, bad);
            assertEquals(List.of("model", "failed"),
                    frames.stream().map(frame -> frame.path("op").asText()).toList());
            assertFalse(frames.toString().contains(marker));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"agentscope", "pi", "google-adk"})
    void lostOrMismatchedToolReplyNeverTriggersRetry(String runtime) throws Exception {
        first.put("runtime", runtime);
        var frames = exchange(true, first, call("lookup"), toolResult.deepCopy().put("id", "9".repeat(32)), reply);
        assertEquals(List.of("model", "tool", "failed"),
                frames.stream().map(frame -> frame.path("op").asText()).toList());
    }

    @Test
    void rejectsMalformedUnterminatedAndOversizedLinesWithoutEcho() throws Exception {
        for (var input : List.of("{\"op\":1,\"op\":2}\n", "{} {}\n", " ".repeat(1_048_576) + "{}\n",
                first.toString(), "null\n")) {
            var out = new ByteArrayOutputStream();
            var worker = new SessionWorker(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out);
            assertThrows(IllegalStateException.class, () -> worker.run(root));
            assertEquals(0, out.size());
        }
    }

    @Test
    void isolatedTransportsHaveNoEndpointCredentialsOrAlternativeServers() throws Exception {
        String model = "studio:" + "1".repeat(64);
        var resolver = PinnedModelResolver.isolated(model);
        assertTrue(resolver.resolve(model).apiKey().isEmpty());
        assertTrue(resolver.resolve(model).baseUrl().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve("studio:" + "2".repeat(64)));
        var calls = new AtomicInteger();
        var mcp = StudioMcpToolClient.isolated(
                List.of(new ToolDefinition("lookup", "", JSON.createObjectNode())),
                (name, args) -> String.valueOf(calls.incrementAndGet()));
        var foreign = new RuntimeAgentSpec.McpServerSpec("foreign", "", List.of("lookup"), Map.of(), "");
        var server = mcp.discoverTools(List.of()).get(0).server();
        assertThrows(SecurityException.class, () -> mcp.discoverTools(List.of(foreign)));
        assertThrows(SecurityException.class, () -> mcp.callTool(foreign, "lookup", JSON.createObjectNode()));
        assertThrows(SecurityException.class, () -> mcp.callTool(server, "missing", JSON.createObjectNode()));
        assertEquals(0, calls.get());
        assertEquals("1", mcp.callTool(server, "lookup", JSON.createObjectNode()));
    }

    private ObjectNode call(String name) {
        first.withObject("/init").withArray("tools").addObject().put("name", name)
                .put("description", "sample").putObject("parametersSchema").put("type", "object");
        var request = reply.deepCopy();
        tool.withObject("/arguments").put("q", "sample");
        request.withObject("/value").put("text", "").put("finishReason", "tool_calls")
                .withArray("toolCalls").addObject().put("name", name).put("id", "id1")
                .put("argumentsJson", tool.get("arguments").toString());
        return request;
    }

    private List<JsonNode> exchange(boolean reject, ObjectNode... requests) throws Exception {
        var input = new ByteArrayOutputStream();
        for (var request : requests) {
            input.write(JSON.writeValueAsBytes(request));
            input.write('\n');
        }
        var out = new ByteArrayOutputStream();
        var worker = new SessionWorker(new ByteArrayInputStream(input.toByteArray()), out);
        if (reject) assertThrows(IllegalStateException.class, () -> worker.run(root));
        else worker.run(root);
        try (var files = Files.list(root)) {
            assertEquals(0, files.count());
        }
        var result = new ArrayList<JsonNode>();
        for (String line : out.toString(StandardCharsets.UTF_8).lines().toList()) result.add(JSON.readTree(line));
        return result;
    }
}
