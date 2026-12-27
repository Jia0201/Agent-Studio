package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** Provider message preparation also runs in the standalone gateway without the AgentScope SDK. */
public final class KnowledgeMessages {
    private KnowledgeMessages() {}
    /** Preserve the timeout category without forwarding the broker's details to the provider. */
    public static final class Timeout extends IllegalStateException {
        private Timeout() { super("KNOWLEDGE_CONTEXT_UNAVAILABLE"); }
    }

    private static final ModelPinClient DEFAULT_BROKER = new ModelPinClient(System::getenv);
    public static final String PREFIX = "[[studio-kb:";
    private static final Pattern MARKER = Pattern.compile(
            "^" + Pattern.quote(PREFIX) + "([a-f0-9]{64}):([1-9][0-9]{0,4})]]\n");

    public static void apply(ObjectNode body, RuntimeModelConfig model) {
        apply(body, model, DEFAULT_BROKER);
    }

    public static void apply(ObjectNode body, RuntimeModelConfig model, ModelPinClient pins) {
        String id = model.modelId();
        String fingerprint = Boolean.TRUE.equals(model.extraParameters().get("studioKnowledge"))
                && id != null && id.startsWith("studio:") ? id.substring(7) : null;
        apply(body, pins, fingerprint);
    }

    public static void apply(ObjectNode body, ModelPinClient pins, String fingerprint) {
        JsonNode messages = body.path("messages");
        JsonNode latest = null;
        for (var message : messages)
            if ("user".equals(message.path("role").asText())) latest = message;
        for (var message : messages) {
            if (!(message instanceof ObjectNode object)) continue;
            boolean current = message == latest && fingerprint != null;
            var content = message.path("content");
            if (content.isTextual()) expand(object, "content", current, pins, fingerprint);
            if (content.isArray()) {
                for (var part : content) {
                    if (part instanceof ObjectNode item && "text".equals(item.path("type").asText())) {
                        expand(item, "text", current, pins, fingerprint);
                        current = false;
                    }
                }
            }
        }
    }

    private static void expand(ObjectNode item, String key, boolean current,
            ModelPinClient pins, String fingerprint) {
        String text = item.path(key).asText("");
        var marker = MARKER.matcher(text);
        if (!marker.find()) return;
        String question = text.substring(marker.end());
        item.put(key, question);
        if (!current) return;
        try {
            // Isolated sessions can append attachment metadata after the original question.
            String original = question.substring(0, Integer.parseInt(marker.group(2)));
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(original.getBytes(StandardCharsets.UTF_8)));
            item.put(key, question + "\n\n" + pins.knowledge(fingerprint, marker.group(1), hash));
        } catch (java.io.InterruptedIOException timeout) {
            throw new Timeout();
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("KNOWLEDGE_CONTEXT_UNAVAILABLE");
        }
    }
}
