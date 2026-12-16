package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.identity.Accounts;
import java.util.Base64;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import okhttp3.Call;

/** Reuse the platform's scoped model resolver and SSE transport. No chat, tool or copied asset. */
final class AssetVision {
    private final ModelConversations models;

    AssetVision(ModelConversations models) {
        this.models = models;
    }

    // Pin the caller's chosen deployment before queueing or running OCR. Never persist the endpoint.
    ObjectNode prepare(Accounts.Actor actor, JsonNode options) throws Exception {
        String prompt = required(options, "prompt", 8000);
        var variant = JSON.createObjectNode().put("deploymentId", options.get("deploymentId").asText());
        var input = JSON.createObjectNode().put("operation", "chat").put("input", prompt);
        var snapshot = models.db.read(c -> {
            models.getModelAssets().access(c, actor);
            return (ObjectNode) models.snapshot(c, actor, variant, input, null);
        });
        boolean chat = false;
        for (var op : snapshot.at("/capabilities/operations")) chat |= "chat".equals(op.textValue());
        if (!chat || !snapshot.at("/capabilities/vision").asBoolean(false))
            throw fail(422, "MODEL_VISION_UNSUPPORTED");
        return snapshot;
    }

    ObjectNode analyze(Accounts.Actor actor, ObjectNode snapshot, byte[] image, String mime,
            BooleanSupplier stopped, java.util.function.Consumer<Call> onCall) throws Exception {
        if (stopped.getAsBoolean()) throw new CancellationException();
        String prompt = snapshot.get("input").asText();
        var messages = snapshot.withArray("messages");
        var message = (ObjectNode) messages.get(messages.size() - 1);
        var content = message.putArray("content");
        String adapter = snapshot.at("/endpoint/adapter").textValue();
        content.addObject().put("type", adapter.equals("openai-responses") ? "input_text" : "text")
                .put("text", prompt);
        var block = content.addObject();
        String encoded = Base64.getEncoder().encodeToString(image);
        switch (adapter) {
            case "anthropic" -> block.put("type", "image").putObject("source")
                    .put("type", "base64").put("media_type", mime).put("data", encoded);
            case "openai-responses" -> block.put("type", "input_image")
                    .put("image_url", "data:" + mime + ";base64," + encoded);
            case "openai" -> block.put("type", "image_url").putObject("image_url")
                    .put("url", "data:" + mime + ";base64," + encoded);
            default -> throw fail(422, "MODEL_VISION_UNSUPPORTED");
        }
        var endpoint = (ObjectNode) snapshot.get("endpoint");
        endpoint.put("timeoutMs", Math.min(120000, Math.max(1, endpoint.path("timeoutMs").asLong(120000))));
        String secret = models.db.read(c -> {
            models.getModelAssets().access(c, actor);
            for (var kind : java.util.List.of("deployment", "provider", "credential")) {
                var current = models.resources.get(c, actor, kind, snapshot.get(kind + "Id").asText(), null, false);
                if (current.path("revision").asLong() != snapshot.get(kind + "Version").asLong()
                        || !current.path("enabled").asBoolean(true) || current.path("revoked").asBoolean())
                    throw fail(409, "MODEL_CHANGED");
                if (kind.equals("credential"))
                    return models.resources.modelSecret(actor, current, snapshot.get("providerId").asText());
            }
            throw fail(409, "MODEL_CHANGED");
        });
        var output = new StringBuilder();
        var part = JSON.createObjectNode();
        if (stopped.getAsBoolean()) throw new CancellationException();
        ModelProvider.execute(models.resources, snapshot, secret, new ModelProvider.Sink() {
            public void call(Call call) {
                onCall.accept(call);
                if (stopped.getAsBoolean()) call.cancel();
            }

            public void delta(String text) {
                if (stopped.getAsBoolean()) throw new CancellationException();
                if (text.length() > 65536 - output.length()) throw fail(413, "VISION_OUTPUT_LIMIT");
                output.append(text);
            }

            public void usage(JsonNode value) {
                // Numeric counts only. Never persist arbitrary upstream fields.
                var usage = part.withObject("/usage");
                for (String field : java.util.List.of("input_tokens", "output_tokens",
                        "prompt_tokens", "completion_tokens", "total_tokens"))
                    if (value.path(field).isIntegralNumber() && value.get(field).canConvertToLong()
                            && value.get(field).asLong() >= 0) usage.set(field, value.get(field));
            }
        });
        if (output.toString().isBlank()) throw fail(502, "VISION_EMPTY");
        return part.put("status", "succeeded").put("text", output.toString())
                .put("model", snapshot.get("model").asText())
                .put("deploymentVersion", snapshot.get("deploymentVersion").asLong());
    }
}
