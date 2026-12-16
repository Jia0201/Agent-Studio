package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AnthropicCodecTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REQUEST = """
            {"model":"example","temperature":0,"messages":[{"role":"system","content":""},
             {"role":"user","content":"lookup"}],"tools":[{"type":"function",
             "function":{"name":"read","parameters":{"type":"object"}}}]}""";
    private static final String ANSWER = """
            {"id":"msg","type":"message","role":"assistant","stop_reason":"end_turn",
             "content":[{"type":"text","text":"ok"}]}""";
    private static final String CALL = """
            {"type":"tool_use","id":"one","name":"read","input":{"value":false}}""";
    private final String key = UUID.randomUUID().toString();

    @Test
    void missingBudgetAndMissingUsageStayDistinctFromExplicitZero() throws Exception {
        var codec = new AnthropicCodec(key);
        var request = JSON.readTree(codec.request(REQUEST, false));
        assertFalse(request.has("system"));
        assertFalse(request.path("stream").asBoolean(true));
        assertEquals(4096, request.path("max_tokens").intValue());
        assertEquals(0, request.path("temperature").asDouble(-1));
        var result = JSON.readTree(codec.complete(ANSWER, false));
        assertEquals("ok", result.at("/choices/0/message/content").asText());
        assertFalse(result.has("usage"));

        var attached = JSON.readTree(ANSWER);
        ((ObjectNode) attached)
                .putObject("usage").put("input_tokens", 0).put("output_tokens", 0);
        var zero = JSON.readTree(new AnthropicCodec(key).complete(attached.toString(), false));
        assertEquals(0, zero.at("/usage/prompt_tokens").asInt(-1));
        assertEquals(0, zero.at("/usage/completion_tokens").asInt(-1));
    }

    @Test
    void preservesToolIdentityAndCombinesResultsInOneUserTurn() throws Exception {
        var codec = new AnthropicCodec(key);
        var input = JSON.readTree(REQUEST);
        var messages = (ArrayNode) input.get("messages");
        var calls = messages.addObject().put("role", "assistant").putArray("tool_calls");
        for (String id : List.of("one", "two")) {
            calls.addObject().put("id", id).putObject("function")
                    .put("name", "read").put("arguments", "{\"x\":0}");
            messages.addObject().put("role", "tool").put("tool_call_id", id).put("content", id);
        }
        var request = JSON.readTree(codec.request(input.toString(), false));
        assertEquals(3, request.path("messages").size());
        assertEquals("tool_use", request.at("/messages/1/content/0/type").asText());
        assertEquals("one", request.at("/messages/2/content/0/tool_use_id").asText());
        assertEquals("two", request.at("/messages/2/content/1/tool_use_id").asText());
        var response = JSON.readTree(codec.complete("""
                {"id":"msg","type":"message","role":"assistant","stop_reason":"tool_use",
                 "content":[%s]}""".formatted(CALL), false));
        assertEquals("{\"value\":false}", response.at("/choices/0/message/tool_calls/0/function/arguments").asText());
    }

    @Test
    void rejectsMalformedUnsupportedAndSecretBearingOutput() {
        for (String output : List.of(
                CALL + "," + CALL,
                CALL.replace("read", "unknown"),
                CALL.replace("false", "\"" + key + "\""),
                CALL.replace("false", "false,\"value\":true"),
                CALL.replace("tool_use", "server_tool_use"),
                "{\"type\":\"thinking\"}," + CALL)) {
            var codec = new AnthropicCodec(key);
            assertDoesNotThrow(() -> codec.request(REQUEST, true));
            var failure = assertThrows(IOException.class, () -> codec.complete("""
                    {"id":"msg","type":"message","role":"assistant","stop_reason":"tool_use",
                     "content":[%s]}""".formatted(output), true));
            assertFalse(failure.toString().contains(key));
            assertNull(failure.getCause());
        }
        assertThrows(IOException.class, () ->
                new AnthropicCodec(key).complete(ANSWER.replace("end_turn", "max_tokens"), false));
    }

    @Test
    void cannotReleasePartialToolEvenAfterTheStopReason() throws Exception {
        var codec = new AnthropicCodec(key);
        codec.request(REQUEST, true);
        var output = new ArrayList<String>();
        for (String event : List.of(
                """
                {"type":"message_start","message":{"type":"message","role":"assistant","id":"msg","content":[]}}""",
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":" + CALL + "}",
                "{\"type\":\"content_block_stop\",\"index\":0}",
                "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}")) {
            assertFalse(codec.event(event, output::add));
            assertTrue(output.isEmpty());
        }
        assertTrue(codec.event("{\"type\":\"message_stop\"}", output::add));
        assertEquals(1, output.size());
        assertEquals("one", JSON.readTree(output.get(0)).at("/choices/0/delta/tool_calls/0/id").asText());
    }

    @Test
    void messageDeltasCarryCumulativeUsageWithoutDoubleCounting() throws Exception {
        var codec = new AnthropicCodec(key);
        var output = new ArrayList<String>();
        for (String event : List.of(
                """
                {"type":"message_start","message":{"type":"message","role":"assistant","id":"msg","content":[]}}""",
                """
                {"type":"message_delta","delta":{},"usage":{"input_tokens":4,"output_tokens":1}}""",
                """
                {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":8}}""")) {
            assertFalse(codec.event(event, output::add));
            assertTrue(output.isEmpty());
        }
        assertTrue(codec.event("""
                {"type":"message_stop"}""", output::add));
        var usage = JSON.readTree(output.get(0)).path("usage");
        assertEquals(4, usage.path("prompt_tokens").asInt(-1));
        assertEquals(8, usage.path("completion_tokens").asInt(-1));
    }

    @Test
    void disallowsRemoteMediaAndCannotElevateMidTurnTextToASystemPrompt() {
        for (String content : List.of(
                """
                {"role":"user","content":[{"type":"image_url","image_url":{"url":"https://example.org/image"}}]}""",
                """
                {"role":"system","content":"later"}""")) {
            String request = REQUEST.replace("\"content\":\"lookup\"}", "\"content\":\"lookup\"}," + content);
            assertThrows(IOException.class, () -> new AnthropicCodec(key).request(request, true));
        }
    }
}
