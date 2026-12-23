package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.events.Event;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.pi.PiSessionTree;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.util.JsonUtils;
import java.io.IOException;
import java.time.Instant;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Private worker wire format. The gateway authenticates and encrypts the bytes and binds
 * them to the owner, session and pinned revision. The digest only detects corruption.
 */
record ConversationCheckpoint(String engine, ArrayNode history, ObjectNode nativeState) {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    static final int MAX_RECORDS = 4096;
    private static final int DIGEST_BYTES = 32;

    ConversationCheckpoint(String engine, ArrayNode history) {
        this(engine, history, null);
    }

    static ConversationCheckpoint nativeState(RuntimeKind kind, ObjectNode state) {
        String field = switch (kind) {
            case AGENTSCOPE -> "context";
            case GOOGLE_ADK -> "events";
            default -> throw new IllegalArgumentException("Unexpected native state");
        };
        if (!(state.get(field) instanceof ArrayNode history)) throw new IllegalArgumentException();
        return new ConversationCheckpoint(kind.engineId(), history, state);
    }

    ConversationCheckpoint {
        if (history.size() > MAX_RECORDS) throw new SessionConversation.ContextLimitException();
        if (history.isEmpty() || Arrays.stream(RuntimeKind.values()).noneMatch(k -> k.engineId().equals(engine))) {
            throw new IllegalArgumentException("Invalid conversation checkpoint");
        }
        for (var record : history) {
            if (!record.isObject() || record.isEmpty()) throw new IllegalArgumentException("Invalid history");
        }
    }

    @Override
    public String toString() {
        return "ConversationCheckpoint[engine=" + engine + ", records=" + history.size() + "]";
    }

    static byte[] fromText(RuntimeKind target, String engine, List<String> texts) throws IOException {
        if (texts == null || texts.isEmpty() || (texts.size() & 1) != 0)
            throw new IllegalArgumentException("Expected complete turns");
        if (texts.size() > MAX_RECORDS) throw new SessionConversation.ContextLimitException();
        long chars = 0;
        for (String text : texts) {
            if (text == null || text.isBlank()) throw new IllegalArgumentException("Empty turn");
            if ((chars += text.length()) > MAX_BYTES) throw new SessionConversation.ContextLimitException();
        }
        if (target == RuntimeKind.PI && RuntimeKind.NATIVE_PI.equals(engine)) {
            var transfer = JSON.createObjectNode().put("engine", engine);
            transfer.set("textTurns", JSON.valueToTree(texts));
            byte[] bytes = JSON.writeValueAsBytes(transfer);
            if (bytes.length > MAX_BYTES) throw new SessionConversation.ContextLimitException();
            return bytes;
        }
        if (!target.engineId().equals(engine)) throw new IllegalArgumentException("Wrong target engine");
        var history = JSON.createArrayNode();
        String parent = null, invocation = null;
        for (int i = 0; i < texts.size(); i++) {
            String text = texts.get(i);
            boolean user = i % 2 == 0;
            switch (target) {
                case AGENTSCOPE -> {
                    var msg = Msg.builder().role(user ? MsgRole.USER : MsgRole.ASSISTANT)
                            .textContent(text).build();
                    history.add(JSON.readTree(JsonUtils.getJsonCodec().toJson(msg)));
                }
                case GOOGLE_ADK -> {
                    if (user) invocation = UUID.randomUUID().toString();
                    var content = Content.builder().role(user ? "user" : "model").parts(Part.fromText(text)).build();
                    var event = Event.builder().author(user ? "user" : StudioConversation.AGENT_NAME)
                            .invocationId(invocation).content(content).build();
                    history.add(JSON.readTree(event.toJson()));
                }
                case PI -> {
                    String id = UUID.randomUUID().toString();
                    var entry = new PiSessionTree.Entry(id, parent, user ? "user" : "assistant",
                            text, null, null, List.of(), Instant.now().toString());
                    history.add(JSON.<com.fasterxml.jackson.databind.JsonNode>valueToTree(entry));
                    parent = id;
                }
            }
        }
        return new ConversationCheckpoint(engine, history).encode();
    }

    byte[] encode() throws IOException {
        var document = JSON.createObjectNode().put("format", nativeState == null ? 1 : 2).put("engine", engine);
        if (nativeState == null) document.set("history", history);
        else document.set("state", nativeState);
        byte[] body = JSON.writeValueAsBytes(document);
        if (body.length > MAX_BYTES - DIGEST_BYTES) throw new SessionConversation.ContextLimitException();
        byte[] result = Arrays.copyOf(body, body.length + DIGEST_BYTES);
        System.arraycopy(digest(body, body.length), 0, result, body.length, DIGEST_BYTES);
        return result;
    }

    static ConversationCheckpoint decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length <= DIGEST_BYTES) throw new IllegalArgumentException();
        if (bytes.length > MAX_BYTES) throw new SessionConversation.ContextLimitException();
        int end = bytes.length - DIGEST_BYTES;
        if (!MessageDigest.isEqual(digest(bytes, end), Arrays.copyOfRange(bytes, end, bytes.length))) {
            throw new IllegalArgumentException("Damaged conversation checkpoint");
        }
        var document = JSON.readTree(bytes, 0, end);
        if (document == null || document.size() != 3 || !document.path("format").isInt())
            throw new IllegalArgumentException("Invalid conversation checkpoint");
        String engine = document.path("engine").textValue();
        if (document.get("format").intValue() == 2 && document.get("state") instanceof ObjectNode state) {
            var kind = Arrays.stream(RuntimeKind.values()).filter(k -> k.engineId().equals(engine))
                    .findFirst().orElseThrow(IllegalArgumentException::new);
            return nativeState(kind, state);
        }
        if (document.get("format").intValue() == 1 && document.get("history") instanceof ArrayNode history)
            return new ConversationCheckpoint(engine, history);
        throw new IllegalArgumentException("Invalid conversation checkpoint");
    }

    private static byte[] digest(byte[] bytes, int length) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes, 0, length);
            return digest.digest();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
