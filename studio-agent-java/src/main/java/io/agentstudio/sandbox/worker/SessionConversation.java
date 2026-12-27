package io.agentstudio.sandbox.worker;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.NativeTeam;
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
    public static final class ContextLimitException extends IllegalStateException {
        public ContextLimitException() {
            super("Conversation exceeds the supported context limit");
        }
    }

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
    private final NativeTeam team;
    private Path workspace;
    private RuntimeKind kind;
    private Conversation engine;
    private ConversationCheckpoint restored;
    private volatile Exchange callback;
    private final List<ToolDefinition> tools = new ArrayList<>();
    private final Set<String> names = new HashSet<>();
    private final Set<String> turns = new HashSet<>();
    private final Set<String> issued = new HashSet<>();
    private final List<ToolCall> pending = new ArrayList<>();
    private String prompt;
    private int maxIters;
    private int contextWindow;
    private String id;
    private int calls;
    private boolean nativeCompaction;
    private boolean compactionPaused;
    private Integer harnessTriggerMessages;
    private int adkCompactionInterval = 8;
    private int adkOverlapSize;
    private int summaries;
    private boolean failed;
    private boolean complete;
    private boolean closed;
    private volatile boolean contextExceeded;

    public SessionConversation(Path root) {
        this(root, NativeTeam.NONE);
    }

    // Only the execution-only adapter may attach a roster. Never parse it from a guest turn.
    public SessionConversation(Path root, NativeTeam team) {
        this.root = root;
        this.team = team;
    }

    NativeTeam team() { return team; }

    // The gateway consumes the exact task previously approved for this member. Each
    // invocation resolves its own grants, including sends to an existing SDK instance.
    synchronized String delegate(String key) {
        require(callback != null && !failed && !complete && team.members().stream().anyMatch(m -> m.key().equals(key)));
        failed = true;
        var output = exchange(frame("member").put("key", key));
        require(output.isTextual() && !output.textValue().isBlank());
        failed = false;
        return output.textValue();
    }

    /**
     * Import only complete, committed user/assistant text pairs when changing engines.
     * Credentials, system messages, grants and executable tool frames never cross engines.
     */
    public static byte[] textCheckpoint(RuntimeKind target, String engineId, List<String> history) {
        try {
            return ConversationCheckpoint.fromText(target, engineId, history);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Invalid text history");
        }
    }

    String prompt() { return prompt; }
    int maxIters() { return maxIters; }
    int contextWindow() { return contextWindow; }
    public boolean nativeCompaction() { return nativeCompaction; }
    boolean compactionPaused() { return compactionPaused; }
    Integer harnessTriggerMessages() { return harnessTriggerMessages; }
    public int adkCompactionInterval() { return adkCompactionInterval; }
    public int adkOverlapSize() { return adkOverlapSize; }
    List<ToolDefinition> tools() { return List.copyOf(tools); }

    /** Stage a checkpoint exactly once. The new turn supplies fresh permissions and transports. */
    public void restore(byte[] checkpoint) {
        require(!closed && !failed && restored == null && engine == null && id == null);
        failed = true;
        try {
            restored = ConversationCheckpoint.decode(checkpoint);
            failed = false;
        } catch (IOException invalid) {
            throw new IllegalArgumentException("Invalid conversation checkpoint");
        }
    }

    /** Only a successful, settled turn may replace the previously committed checkpoint. */
    public byte[] checkpoint() {
        require(!closed && !failed && complete && pending.isEmpty() && callback == null && engine != null);
        try {
            return engine.checkpoint().encode();
        } catch (ContextLimitException limit) {
            throw limit;
        } catch (Exception invalid) {
            throw new IllegalStateException("Could not capture conversation checkpoint");
        }
    }

    /** An idle Harness keeps its tools and model adapter, never a second on-disk chat history. */
    public void clearTurnState() {
        require(!closed && !failed && complete && pending.isEmpty() && callback == null);
        if (engine instanceof HarnessConversation harness) harness.clearTurnState();
        // Durable sessions fence run IDs in MySQL, including after process restart.
        turns.clear();
        issued.clear();
    }

    public void resumeCommitted(byte[] checkpoint) throws Exception {
        require(!closed && !failed && complete && callback == null && checkpoint != null);
        if (engine instanceof HarnessConversation harness)
            harness.restore(ConversationCheckpoint.decode(checkpoint));
    }

    /** Builds the authorized session's SDK only. No input, callback, model or tool invocation. */
    public synchronized void prepare(String runtime, JsonNode init) throws Exception {
        require(!closed && engine == null && id == null && restored == null && callback == null);
        require(JSON.writeValueAsBytes(init).length <= MAX_BYTES);
        initialize(runtime, init);
    }

    private void initialize(String runtime, JsonNode init) throws Exception {
        kind = RuntimeKind.parse(runtime);
        require(restored == null || restored.engine().equals(kind.engineId()));
        configure(init);
        String slot = UUID.randomUUID().toString();
        if (restored != null && restored.nativeState() != null) {
            var state = restored.nativeState();
            slot = switch (kind) {
                case AGENTSCOPE -> state.path("session_id").asText();
                case GOOGLE_ADK -> state.path("userId").asText().replaceFirst("^isolated:", "");
                default -> throw new IllegalArgumentException("Unexpected native state");
            };
            require(UUID.fromString(slot).toString().equals(slot));
        }
        engine = switch (kind) {
            case AGENTSCOPE -> {
                workspace = Files.createTempDirectory(root, "session-");
                yield new HarnessConversation(workspace, slot, this);
            }
            case PI, GOOGLE_ADK -> new StudioConversation(kind, slot, this);
        };
        if (restored != null) {
            try {
                engine.restore(restored);
                restored = null;
            } catch (Exception invalid) {
                throw new IllegalArgumentException("Invalid native conversation history");
            }
        }
    }

    // The owner serializes turns. Do not hold the callback monitor while waiting for an SDK thread.
    public ObjectNode turn(JsonNode request, Exchange exchange) throws Exception {
        return turn(request, exchange, () -> {});
    }

    public ObjectNode turn(JsonNode request, Exchange exchange, Runnable onStart) throws Exception {
        require(!closed && !failed && callback == null);
        failed = true;
        require(JSON.writeValueAsBytes(request).length <= MAX_BYTES);
        begin(request, engine == null);
        if (engine == null) initialize(request.get("runtime").textValue(), request.get("init"));
        require(kind.id().equals(request.get("runtime").textValue()));
        failed = false;
        callback = exchange;
        try {
            onStart.run();
            String output = engine.turn(request.get("text").textValue());
            require(!failed && complete && pending.isEmpty() && output != null);
            return frame("done").put("output", output);
        } catch (Exception failure) {
            failed = true;
            // Frameworks may translate a model callback exception into a generic failed event.
            if (contextExceeded) throw new ContextLimitException();
            throw failure;
        } finally {
            callback = null;
        }
    }

    @Override public void close() throws Exception {
        if (closed) return;
        closed = true;
        restored = null;
        try {
            if (engine != null) engine.close();
        } finally {
            engine = null;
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
        summaries = 0;
        issued.clear();
        complete = false;
    }

    private void configure(JsonNode init) {
        require(init.isObject() && (!init.has("nativeCompaction") || init.get("nativeCompaction").isBoolean())
                && init.path("systemPrompt").isTextual()
                && init.path("maxIters").isInt() && init.path("tools").isArray());
        nativeCompaction = init.path("nativeCompaction").asBoolean(false);
        int fields = init.has("nativeCompaction") ? 4 : 3;
        if (init.has("contextWindow")) {
            var window = init.get("contextWindow");
            require(kind == RuntimeKind.AGENTSCOPE && window.isInt() && window.intValue() > 0);
            contextWindow = window.intValue();
            fields++;
        }
        if (init.has("compactionPaused")) {
            require(nativeCompaction && kind != RuntimeKind.PI && init.get("compactionPaused").isBoolean());
            compactionPaused = init.get("compactionPaused").booleanValue();
            fields++;
        }
        if (init.has("harnessCompaction")) {
            var config = init.get("harnessCompaction");
            require(nativeCompaction && kind == RuntimeKind.AGENTSCOPE && config.isObject()
                    && config.size() == 1 && config.path("triggerMessages").isInt());
            harnessTriggerMessages = config.get("triggerMessages").intValue();
            require(harnessTriggerMessages == 0 || harnessTriggerMessages > 20
                    && harnessTriggerMessages <= ConversationCheckpoint.MAX_RECORDS);
            fields++;
        }
        if (init.has("adkCompaction")) {
            var config = init.get("adkCompaction");
            require(nativeCompaction && kind == RuntimeKind.GOOGLE_ADK && config.isObject()
                    && config.size() == 2 && config.path("compactionInterval").isInt()
                    && config.path("overlapSize").isInt());
            adkCompactionInterval = config.get("compactionInterval").intValue();
            adkOverlapSize = config.get("overlapSize").intValue();
            require(adkCompactionInterval >= 1 && adkCompactionInterval <= 100
                    && adkOverlapSize >= 0 && adkOverlapSize < adkCompactionInterval);
            fields++;
        }
        require(init.size() == fields);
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

    private JsonNode completion(String operation, List<ChatMessage> messages) {
        if (messages.size() > ConversationCheckpoint.MAX_RECORDS) {
            contextExceeded = true;
            throw new ContextLimitException();
        }
        JsonNode value = exchange(frame(operation).set("messages", JSON.valueToTree(messages)));
        require(value.isObject() && value.size() == 4 && value.path("text").isTextual()
                && value.path("reasoning").isTextual() && value.path("finishReason").isTextual()
                && value.path("toolCalls").isArray());
        return value;
    }

    // The native engine may request a summary before reasoning or after the final answer.
    // It cannot schedule tools, mark the turn complete or replace the user-visible answer.
    public synchronized CompletionResult summarize(List<ChatMessage> messages) {
        require(nativeCompaction && !compactionPaused && !failed && callback != null && pending.isEmpty());
        failed = true;
        require(++summaries <= maxIters);
        JsonNode value = completion("summarize", messages);
        require(value.get("toolCalls").isEmpty() && !value.get("text").textValue().isBlank());
        failed = false;
        return new CompletionResult(value.get("text").textValue(), "", List.of(),
                value.get("finishReason").textValue());
    }

    // Serialize callbacks even if the SDK executes tools concurrently. A failed exchange poisons
    // the turn permanently, including when a framework converts exceptions to tool observations.
    synchronized CompletionResult model(List<ChatMessage> messages) {
        require(!failed && !complete && pending.isEmpty());
        failed = true;
        require(++calls <= maxIters);
        JsonNode value = completion("model", messages);
        var proposals = new ArrayList<ToolCall>();
        for (JsonNode call : value.get("toolCalls")) {
            require(call.isObject() && call.size() == 3 && call.path("id").isTextual()
                    && !call.get("id").textValue().isBlank() && issued.add(call.get("id").textValue())
                    && call.path("name").isTextual() && (names.contains(call.get("name").textValue()) || team.owns(call.get("name").textValue()))
                    && call.path("argumentsJson").isTextual());
            String raw = call.get("argumentsJson").textValue();
            require(arguments(raw).isObject());
            var proposal = new ToolCall(call.get("id").textValue(), call.get("name").textValue(), raw);
            proposals.add(proposal);
            if (!team.owns(proposal.name())) pending.add(proposal);
        }
        complete = proposals.isEmpty();
        require(complete || calls < maxIters);
        failed = false;
        return new CompletionResult(value.get("text").textValue(), "", List.copyOf(proposals),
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
            if (JSON.writeValueAsBytes(request).length > MAX_BYTES) {
                contextExceeded = "model".equals(request.path("op").textValue())
                        || "summarize".equals(request.path("op").textValue());
                throw new IllegalArgumentException();
            }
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
