package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Synthetic OpenAI-compatible model, only for the local creation-to-runtime integration test. */
public final class ControlledStrategyModel implements AutoCloseable {
    private final HttpServer server;
    private final AtomicReference<String> child = new AtomicReference<>();
    private final AtomicReference<JsonNode> proposal = new AtomicReference<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicReference<AssertionError> failure = new AtomicReference<>();

    private final boolean rejection;

    public ControlledStrategyModel() throws IOException {
        this(0, false);
    }

    ControlledStrategyModel(int port, boolean rejection) throws IOException {
        this.rejection = rejection;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/v1/chat/completions", this::respond);
        server.start();
    }

    public String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    public void target(String key) {
        require(key != null && key.matches("[A-Za-z][A-Za-z0-9_-]{0,63}"), "Invalid child key");
        require(child.compareAndSet(null, key), "Target must be fixed once");
    }

    void expectBuilder(JsonNode policy) {
        require(proposal.compareAndSet(null, policy.deepCopy()), "Unexpected second proposal");
    }

    int calls() {
        if (failure.get() != null) throw failure.get();
        return requests.get();
    }

    public void verify() {
        AssertionError error = failure.get();
        if (error != null) throw error;
        require(requests.get() == (rejection ? 4 : 5), "Unexpected model call count " + requests.get());
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private void respond(HttpExchange exchange) throws IOException {
        var edit = proposal.getAndSet(null);
        int sequence = edit == null ? requests.incrementAndGet() : 0;
        try (exchange) {
            try {
                require(failure.get() == null, "Request after scenario failure");
                require(
                        "POST".equals(exchange.getRequestMethod())
                                && "/v1/chat/completions"
                                        .equals(exchange.getRequestURI().getPath()),
                        "Invalid request route");
                require(child.get() != null, "No authorized target set");
                byte[] input = exchange.getRequestBody().readNBytes(1048577);
                require(input.length <= 1048576, "Oversize chat request");
                JsonNode request = JSON.readTree(input);
                require(
                        request != null && request.path("messages").isArray(),
                        "Invalid message list");
                require(request.path("stream").asBoolean(), "Expected streaming chat completion");
                ObjectNode delta = edit == null ? message(sequence, request) : proposal(request, edit);
                String reason = delta.has("tool_calls") ? "tool_calls" : "stop";
                var chunk =
                        JSON.createObjectNode()
                                .put("id", "controlled_" + sequence)
                                .put("object", "chat.completion.chunk")
                                .put("model", request.path("model").asText("controlled"));
                exchange.getResponseHeaders()
                        .set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                try (var out = exchange.getResponseBody()) {
                    var choice =
                            chunk.putArray("choices")
                                    .addObject()
                                    .put("index", 0)
                                    .putNull("finish_reason");
                    choice.set("delta", delta);
                    write(out, chunk);
                    choice.put("finish_reason", reason).putObject("delta");
                    write(out, chunk);
                    chunk.putArray("choices");
                    chunk.putObject("usage")
                            .put("prompt_tokens", 8)
                            .put("completion_tokens", 5)
                            .put("total_tokens", 13);
                    write(out, chunk);
                    out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (AssertionError assertion) {
                failure.compareAndSet(null, assertion);
                if (exchange.getResponseCode() < 0) exchange.sendResponseHeaders(400, -1);
            } catch (Exception ignored) {
                // Exceptions from JSON parsers or transports can contain raw request data.
                failure.compareAndSet(
                        null,
                        new AssertionError("Controlled transport failed at call " + sequence));
                if (exchange.getResponseCode() < 0) exchange.sendResponseHeaders(400, -1);
            }
        }
    }

    private static ObjectNode proposal(JsonNode request, JsonNode policy) throws IOException {
        var messages = request.path("messages");
        require(messages.toString().contains("Agent Studio 内部的 Agent 创建助手"), "Not a builder request");
        var context = JSON.readTree(messages.get(messages.size()-1).path("content").asText());
        require("创建计划团队".equals(context.path("input").asText()), "Unexpected builder prompt");
        var model = context.path("defaultModel").asText();
        require(model.matches("model[0-9]+") && context.path("catalog").has(model), "Model alias missing");
        var content = JSON.createObjectNode().put("reply","【受控测试模型】请核对团队配置。");
        content.putObject("changes").put("name","委派确认验收").put("systemPrompt","请按计划执行")
                .put("deploymentId", model).set("execution",policy);
        return JSON.createObjectNode().put("role","assistant").put("content",content.toString());
    }

    private ObjectNode message(int sequence, JsonNode request) {
        var delta = JSON.createObjectNode().put("role", "assistant");
        if (rejection && sequence == 3) {
            require(!request.get("messages").toString().contains("Shared progress:"),
                    "Rejected delegation invoked child");
            require(request.get("messages").toString().contains("rejected by human approval"),
                    "Leader did not receive the official denial");
            return tool(delta, request, sequence, "studio_plan", Map.of("action", "advance"));
        }
        if (rejection && sequence == 4) return delta.put("content", "delegation declined");
        return switch (sequence) {
            case 1 ->
                    tool(
                            delta,
                            request,
                            sequence,
                            "studio_plan",
                            Map.of("action", "create", "steps", List.of("delegate")));
            case 2 ->
                    tool(
                            delta,
                            request,
                            sequence,
                            "agent_spawn",
                            Map.of(
                                    "phase",
                                    "delegate",
                                    "agent_id",
                                    child.get(),
                                    "task_id",
                                    "check",
                                    "task",
                                    "read"));
            case 3 -> {
                require(
                        request.get("messages").toString().contains("Shared progress:"),
                        "Child missing shared progress");
                yield delta.put("content", "child answer");
            }
            case 4 -> {
                require(
                        request.get("messages").toString().contains("child answer"),
                        "Leader missing child response");
                yield tool(delta, request, sequence, "studio_plan", Map.of("action", "advance"));
            }
            case 5 -> delta.put("content", "leader summary");
            default -> throw new AssertionError("Unexpected extra model call");
        };
    }

    private static ObjectNode tool(
            ObjectNode delta,
            JsonNode request,
            int sequence,
            String name,
            Map<String, Object> input) {
        boolean advertised = false;
        for (var tool : request.path("tools"))
            if (name.equals(tool.at("/function/name").asText())) advertised = true;
        require(advertised, "Missing advertised tool " + name + " at call " + sequence);
        delta.putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("index", 0)
                .put("id", "controlled_tool_" + sequence)
                .put("type", "function")
                .putObject("function")
                .put("name", name)
                .put("arguments", JSON.valueToTree(input).toString());
        return delta;
    }

    private static void write(OutputStream out, ObjectNode chunk) throws IOException {
        out.write(("data: " + chunk + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
