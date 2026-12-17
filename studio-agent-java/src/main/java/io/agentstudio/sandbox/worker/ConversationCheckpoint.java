package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;

import com.fasterxml.jackson.databind.node.ArrayNode;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Private worker wire format. The gateway authenticates and encrypts the bytes and binds
 * them to the owner, session and pinned revision. The digest only detects corruption.
 */
record ConversationCheckpoint(String engine, ArrayNode history) {
    static final int MAX_BYTES = 4 * 1024 * 1024;
    static final int MAX_RECORDS = 4096;
    private static final int DIGEST_BYTES = 32;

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

    byte[] encode() throws IOException {
        var document = JSON.createObjectNode().put("format", 1).put("engine", engine);
        document.set("history", history);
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
        if (document == null || document.size() != 3 || !document.path("format").isInt()
                || document.path("format").intValue() != 1 || !(document.get("history") instanceof ArrayNode history)) {
            throw new IllegalArgumentException("Invalid conversation checkpoint");
        }
        return new ConversationCheckpoint(document.path("engine").textValue(), history);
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
