package io.agentstudio.sandbox.worker;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolDefinition;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Shared native loop for the offline worker and the execution-only gateway. No shell,
 * direct file tools or endpoint access. Each turn receives a single scoped callback.
 */
public final class SessionConversation implements AutoCloseable {
    @FunctionalInterface
    public interface Exchange {
        ObjectNode reply(ObjectNode request) throws Exception;
    }

    static final int MAX_BYTES = 1_048_576;
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    static {
        JSON.getFactory().setStreamReadConstraints(
                StreamReadConstraints.builder().maxNestingDepth(64).build());
    }

    private final Path root;
    private Path workspace;
    private RuntimeKind kind;
    private Conversation engine;
    private volatile Exchange callback;
    private final List<ToolDefinition> tools = new ArrayList<>();
    private final Set<String> names = new HashSet<>();
    private final Set<String> turns = new HashSet<>();
    private final Set<String> issued = new HashSet<>();
    private final List<ToolCall> pending = new ArrayList<>();
    private String prompt;
    private int maxIters;
    private String id;
    private int calls;
    private boolean failed;
    private boolean complete;

    public SessionConversation(Path root) {
        this.root = root;
    }

    String prompt() { return prompt; }
    int maxIters() { return maxIters; }
    List<ToolDefinition> tools() { return List.copyOf(tools); }

    // The owner serializes turns. Do not hold the callback monitor while waiting for an SDK thread.
    public ObjectNode turn(JsonNode request, Exchange exchange) throws Exception {
        require(!failed && callback == null);
        require(JSON.writeValueAsBytes(request).length <= MAX_BYTES);
        begin(request, engine == null);
        if (engine == null) {
            kind = RuntimeKind.parse(request.get("runtime").textValue());
            configure(request.get("init"));
            String slot = UUID.randomUUID().toString();
            engine = switch (kind) {
                case AGENTSCOPE -> {
                    workspace = Files.createTempDirectory(root, "session-");
                    yield new HarnessConversation(workspace, slot, this);
                }
                case PI, GOOGLE_ADK -> new StudioConversation(kind, slot, this);
            };
        }
        require(kind.id().equals(request.get("runtime").textValue()));
        callback = exchange;
        try {
            String output = engine.turn(request.get("text").textValue());
            require(!failed && complete && pending.isEmpty() && output != null);
            return frame("done").put("output", output);
        } finally {
            callback = null;
        }
    }

    @Override public void close() throws Exception {
        try {
            if (engine != null) engine.close();
        } finally {
            if (workspace != null && Files.exists(workspace)) {
                try (var paths = Files.walk(workspace)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
        }
    }

    private void begin(JsonNode request, boolean first) {
        require(request.path("id").isTextual() && request.get("id").textValue().matches("[a-f0-9]{32}"));
        id = request.get("id").textValue();
        require(turns.add(id) && "turn".equals(request.path("op").textValue())
                && request.size() == (first ? 5 : 4) && request.has("init") == first
                && request.path("runtime").isTextual()
                && Set.of("agentscope", "pi", "google-adk").contains(request.get("runtime").textValue())
                && request.path("text").isTextual() && !request.get("text").textValue().isBlank());
        calls = 0;
        issued.clear();
        complete = false;
    }

    private void configure(JsonNode init) {
        require(init.isObject() && init.size() == 3 && init.path("systemPrompt").isTextual()
                && init.path("maxIters").isInt() && init.path("tools").isArray());
        prompt = init.get("systemPrompt").textValue();
        maxIters = init.get("maxIters").intValue();
        require(maxIters > 0 && maxIters <= 32);
        for (JsonNode tool : init.get("tools")) {
            require(tool.isObject() && tool.size() == 3 && tool.path("name").isTextual()
                    && tool.path("description").isTextual() && tool.path("parametersSchema").isObject());
            String name = tool.get("name").textValue();
            require(name.matches("[a-zA-Z0-9_-]{1,64}") && names.add(name));
            tools.add(new ToolDefinition(name, tool.get("description").textValue(), tool.get("parametersSchema")));
        }
    }

    // Serialize callbacks even if the SDK executes tools concurrently. A failed exchange poisons
    // the turn permanently, including when a framework converts exceptions to tool observations.
    synchronized CompletionResult model(List<ChatMessage> messages) {
        require(!failed && !complete && pending.isEmpty());
        failed = true;
        require(++calls <= maxIters);
        JsonNode value = exchange(frame("model").set("messages", JSON.valueToTree(messages)));
        require(value.isObject() && value.size() == 4 && value.path("text").isTextual()
                && value.path("reasoning").isTextual() && value.path("finishReason").isTextual()
                && value.path("toolCalls").isArray());
        for (JsonNode call : value.get("toolCalls")) {
            require(call.isObject() && call.size() == 3 && call.path("id").isTextual()
                    && !call.get("id").textValue().isBlank() && issued.add(call.get("id").textValue())
                    && call.path("name").isTextual() && names.contains(call.get("name").textValue())
                    && call.path("argumentsJson").isTextual());
            String raw = call.get("argumentsJson").textValue();
            require(arguments(raw).isObject());
            pending.add(new ToolCall(call.get("id").textValue(), call.get("name").textValue(), raw));
        }
        complete = pending.isEmpty();
        require(complete || calls < maxIters);
        failed = false;
        return new CompletionResult(value.get("text").textValue(), "", List.copyOf(pending),
                value.get("finishReason").textValue());
    }

    synchronized String tool(String name, JsonNode args) {
        require(!failed && !complete);
        failed = true;
        var call = pending.stream().filter(c -> c.name().equals(name)
                && arguments(c.argumentsJson()).equals(args)).findFirst().orElseThrow();
        pending.remove(call);
        JsonNode value = exchange(frame("tool").put("name", name).set("arguments", args));
        require(value.isTextual());
        failed = false;
        return value.textValue();
    }

    private static JsonNode arguments(String json) {
        try {
            return JSON.readTree(json);
        } catch (IOException invalid) {
            throw new IllegalArgumentException();
        }
    }

    private ObjectNode frame(String op) {
        return JSON.createObjectNode().put("op", op).put("id", id);
    }

    private JsonNode exchange(ObjectNode request) {
        try {
            require(JSON.writeValueAsBytes(request).length <= MAX_BYTES);
            JsonNode reply = callback.reply(request);
            require(JSON.writeValueAsBytes(reply).length <= MAX_BYTES);
            require(reply != null && reply.size() == 3 && "result".equals(reply.path("op").textValue())
                    && id.equals(reply.path("id").textValue()) && reply.has("value"));
            return reply.get("value");
        } catch (Exception invalid) {
            throw new IllegalStateException("Session callback rejected");
        }
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException();
    }
}
