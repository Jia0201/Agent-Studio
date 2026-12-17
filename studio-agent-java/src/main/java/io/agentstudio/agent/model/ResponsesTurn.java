package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.util.*;

/**
 * Stateless Responses calls must send back the provider's opaque reasoning items with
 * their tool calls. Never expose them as model text, tool arguments, evidence or history.
 * Owned by a single agent invocation (or a single session gateway Run), never a cached model.
 */
public final class ResponsesTurn {
    private static final int MAX_CHARS = 2 << 20;
    private record Continuation(String tool, List<JsonNode> items) {}
    private final Map<String, Continuation> byCall = new HashMap<>();
    private int size;

    synchronized void remember(JsonNode output, String key) throws IOException {
        var items = new ArrayList<JsonNode>();
        var batch = new HashMap<String, Continuation>();
        int added = 0;
        for (var item : output) {
            if ("reasoning".equals(item.path("type").asText())) {
                String encrypted = item.path("encrypted_content").textValue();
                if (encrypted == null || encrypted.isBlank() || encrypted.contains(key)
                        || encrypted.length() > MAX_CHARS - size - added || items.size() >= 32)
                    throw new ResponsesCodec.MissingContinuation();
                var safe = JsonNodeFactory.instance.objectNode().put("type","reasoning")
                        .put("encrypted_content", encrypted);
                safe.putArray("summary");
                added += encrypted.length();
                items.add(safe);
            } else if ("function_call".equals(item.path("type").asText()) && !items.isEmpty()) {
                String id = item.path("call_id").asText();
                if (id.length() > 512 || byCall.containsKey(id) || batch.containsKey(id))
                    throw new ResponsesCodec.MissingContinuation();
                batch.put(id, new Continuation(item.path("name").asText(), List.copyOf(items)));
                items.clear();
            }
        }
        if (batch.isEmpty() || !items.isEmpty() || byCall.size() + batch.size() > 128)
            throw new ResponsesCodec.MissingContinuation();
        byCall.putAll(batch);
        size += added;
    }

    synchronized void append(ArrayNode input, String id, String tool) throws IOException {
        var continuation = byCall.get(id);
        if (continuation == null) return;
        if (!continuation.tool.equals(tool)) throw new ResponsesCodec.MissingContinuation();
        continuation.items.forEach(input::add);
    }

    public synchronized void clear() {
        byCall.clear();
        size = 0;
    }
}
