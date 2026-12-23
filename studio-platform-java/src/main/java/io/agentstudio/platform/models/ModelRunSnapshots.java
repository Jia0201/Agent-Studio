package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.parameters.ModelParameters;
import io.agentstudio.platform.parameters.PlaygroundParameters;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;

import java.sql.Connection;
import java.util.Set;

/** Builds immutable run snapshots, resolves parameters and renders prompt templates. */
final class ModelRunSnapshots {
    private final ModelConversations owner;
    private final Resources resources;

    ModelRunSnapshots(ModelConversations owner, Resources resources) {
        this.owner = owner;
        this.resources = resources;
    }

    /** Resolve each variant independently before freezing the actual values for a run. */
    ModelConversations.RunParameters runParameters(
            JsonNode model, JsonNode variant, JsonNode input, ObjectNode systemTemplate) {
        if (variant.has("parameters") && !ModelParameters.valid(variant.get("parameters")))
            throw fail(400, "INVALID_PARAMETERS");
        if (variant.has("parameterSettings"))
            resources.validate("parameter-settings", variant.get("parameterSettings"));
        String operation = input.path("operation").asText("chat");
        boolean providerDefault = input.has("parameterBase");
        var settings = ModelConversations.object();
        if (!providerDefault
                && model.path("personalDefaults").path(operation) instanceof ObjectNode defaults)
            settings.setAll(defaults);
        variant.path("parameters").fields().forEachRemaining(entry ->
                settings.set(entry.getKey(),
                        ModelConversations.object().put("mode", "custom").set("value", entry.getValue())));
        variant.path("parameterSettings").fields().forEachRemaining(entry -> {
            if (!"inherit".equals(entry.getValue().path("mode").asText()))
                settings.set(entry.getKey(), entry.getValue());
        });
        if (systemTemplate != null)
            settings.set("system", ModelConversations.object().put("mode", "custom")
                    .set("value", systemTemplate.get("renderedPrompt")));
        var definitions = providerDefault
                ? PlaygroundParameters.definitions(model, operation)
                : ModelParameters.definitions(model, operation);
        return new ModelConversations.RunParameters(settings, ModelParameters.resolve(definitions, settings));
    }

    JsonNode snapshot(
            Connection c, Accounts.Actor a, JsonNode variant, JsonNode input, String conversation)
            throws Exception {
        String op = input.path("operation").asText("chat");
        if (ModelAsyncRuns.selects(resources, c, a, variant, op))
            return owner.asyncRuns.snapshot(c, a, variant, input);
        if (ModelSpeechProvider.OPERATIONS.contains(input.path("operation").asText()))
            return speechSnapshot(c, a, variant, input);
        if (ModelStructuredProvider.OPERATIONS.contains(input.path("operation").asText()))
            return ModelStructuredProvider.snapshot(owner, c, a, variant, input);
        if (!op.equals("chat"))
            return ModelMediaProvider.snapshot(owner, c, a, variant, input);
        var modelAssets = owner.getModelAssets();
        String deploymentId = ModelConversations.uuid(variant, "deploymentId");
        var model = resources.get(c, a, "deployment", deploymentId, null, false);
        if (!model.path("enabled").asBoolean()) throw fail(400, "MODEL_DISABLED");
        var config = model.path("config");
        String providerId = model.path("providerId").asText(),
                credentialId = model.path("credentialId").asText();
        var provider = resources.get(c, a, "provider", providerId, null, false);
        var cred = resources.get(c, a, "credential", credentialId, null, false);
        if (!cred.path("enabled").asBoolean()
                || cred.path("revoked").asBoolean()
                || !cred.path("providerId").asText().equals(providerId))
            throw fail(400, "CREDENTIAL_UNAVAILABLE");
        ObjectNode systemTemplate =
                variant.hasNonNull("systemPromptTemplate")
                        ? template(c, a, variant.get("systemPromptTemplate"), "system")
                        : null;
        var parameters = runParameters(model, variant, input, systemTemplate);
        var resolved = parameters.resolved();
        if (resolved.parameters().has("tools"))
            throw fail(400, "PLAYGROUND_TOOL_EXECUTION_UNSUPPORTED");
        var endpoint =
                config.path("endpointConfig").path("chat").isObject()
                        ? (ObjectNode) config.path("endpointConfig").path("chat").deepCopy()
                        : ModelConversations.object();
        String adapter = endpoint.path("adapter").asText(provider.path("protocol").asText());
        if (!Set.of("openai", "openai-responses", "anthropic").contains(adapter))
            throw fail(501, "MODEL_ADAPTER_NOT_MIGRATED");
        endpoint.put("adapter", adapter);
        String base =
                endpoint.path("addressMode").asText().equals("model-base")
                        ? endpoint.path("baseUrlOverride").asText()
                        : provider.path("baseUrl").asText();
        String suffix =
                adapter.equals("anthropic")
                        ? "/messages"
                        : adapter.equals("openai-responses") ? "/responses" : "/chat/completions";
        String url =
                endpoint.path("addressMode").asText().equals("full-url")
                        ? endpoint.path("requestUrl").asText()
                        : base.replaceAll("/$", "") + suffix;
        endpoint.put("requestUrl", url);
        if (!endpoint.has("timeoutMs")) endpoint.put("timeoutMs", 120000);
        var snap =
                ModelConversations.object()
                        .put("operation", "chat")
                        .put("deploymentId", deploymentId)
                        .put("deploymentVersion", model.path("revision").asLong())
                        .put("providerId", providerId)
                        .put("providerVersion", provider.path("revision").asLong())
                        .put("credentialId", credentialId)
                        .put("credentialVersion", cred.path("revision").asLong())
                        .put("protocol", provider.path("protocol").asText())
                        .put("baseUrl", base)
                        .put("model", config.path("model").asText())
                        .put("input", input.path("input").asText())
                        .put("parameterDefinitionVersion", resolved.version());
        if (input.hasNonNull("promptTemplate")) {
            var rendered = template(c, a, input.get("promptTemplate"), "chat");
            if (!rendered.path("renderedPrompt").asText().equals(input.path("input").asText()))
                throw fail(400, "PROMPT_RENDER_MISMATCH");
            snap.setAll(rendered);
        }
        if (systemTemplate != null) snap.set("systemPromptTemplate", systemTemplate);
        var capabilities = CatalogVision.capabilities(model, provider);
        snap.set("capabilities", capabilities);
        snap.set("parameters", resolved.parameters());
        snap.set("omittedParameters", resolved.omitted());
        snap.set("parameterSettings", parameters.settings());
        snap.set("endpoint", endpoint);
        if (input.has("attachments")) snap.set("attachments", input.get("attachments"));
        else snap.putArray("attachments");
        var pins =
                modelAssets == null
                        ? ConfigurationStore.JSON.createArrayNode()
                        : modelAssets.pin(
                                c,
                                a,
                                input.path("attachments"),
                                input.hasNonNull("assetSessionId")
                                        ? input.path("assetSessionId").asText()
                                        : null);
        if (!pins.isEmpty() && !capabilities.path("vision").asBoolean())
            throw fail(400, "MODEL_VISION_UNSUPPORTED");
        snap.set("assetPins", pins);
        var messages = snap.putArray("messages");
        if (resolved.parameters().has("system"))
            messages.add(
                    ModelConversations.object()
                            .put("role", "system")
                            .put("content", resolved.parameters().path("system").asText()));
        if (conversation != null)
            for (var past :
                    rows(
                            c,
                            "SELECT snapshot_json,output_text FROM studio_model_run_view WHERE"
                                + " conversation_id=? AND side=? AND status='succeeded' ORDER BY"
                                + " created_at,id",
                            conversation,
                            variant.path("side").asText())) {
                var previous = ModelConversations.parse(text(past, "snapshot_json"));
                var user =
                        ModelConversations.object()
                                .put("role", "user")
                                .put("content", previous.path("input").asText());
                if (capabilities.path("vision").asBoolean() && previous.has("assetPins"))
                    user.set("assetPins", previous.get("assetPins"));
                messages.add(user);
                messages.add(
                        ModelConversations.object()
                                .put("role", "assistant")
                                .put("content", text(past, "output_text")));
            }
        if (messages.size() > 400) throw fail(400, "CONVERSATION_CONTEXT_LIMIT");
        var current = ModelConversations.object().put("role", "user").put("content", input.path("input").asText());
        if (!pins.isEmpty()) current.set("assetPins", pins);
        messages.add(current);
        if (input.has("assetSessionId")) snap.set("assetSessionId", input.get("assetSessionId"));
        return snap;
    }

    JsonNode speechSnapshot(Connection c, Accounts.Actor actor, JsonNode variant, JsonNode input)
            throws Exception {
        var modelAssets = owner.getModelAssets();
        String op = input.path("operation").asText();
        if (modelAssets == null || modelAssets.blobs == null)
            throw fail(503, "ASSET_STORE_UNAVAILABLE");
        if (op.equals("tts") && modelAssets.generated == null)
            throw fail(503, "GENERATED_ASSET_STORE_UNAVAILABLE");
        if (!input.path("mode").asText("conversation").equals("experiment")
                || input.hasNonNull("conversationId"))
            throw fail(400, "SPEECH_EXPERIMENT_REQUIRED");
        if (input.has("documents") || variant.hasNonNull("systemPromptTemplate"))
            throw fail(400, "SPEECH_INPUT_UNSUPPORTED");
        String session = ModelConversations.uuid(input, "assetSessionId");
        modelAssets.session(c, actor, session);
        String deployment = ModelConversations.uuid(variant, "deploymentId");
        var model = resources.get(c, actor, "deployment", deployment, null, false);
        if (!model.path("enabled").asBoolean()) throw fail(400, "MODEL_DISABLED");
        var config = model.path("config");
        String providerId = model.path("providerId").asText(),
                credentialId = model.path("credentialId").asText();
        var provider = resources.get(c, actor, "provider", providerId, null, false);
        var credential = resources.get(c, actor, "credential", credentialId, null, false);
        if (!credential.path("enabled").asBoolean()
                || credential.path("revoked").asBoolean()
                || !credential.path("providerId").asText().equals(providerId))
            throw fail(400, "CREDENTIAL_UNAVAILABLE");
        var parameters = runParameters(model, variant, input, null);
        var resolved = parameters.resolved();
        var endpoint =
                config.path("endpointConfig").path(op).isObject()
                        ? (ObjectNode) config.path("endpointConfig").path(op).deepCopy()
                        : ModelConversations.object();
        String adapter = endpoint.path("adapter").asText(provider.path("protocol").asText());
        if (!adapter.equals("openai")) throw fail(501, "MODEL_SPEECH_ADAPTER_NOT_MIGRATED");
        endpoint.put("adapter", adapter);
        String base =
                endpoint.path("addressMode").asText().equals("model-base")
                        ? endpoint.path("baseUrlOverride").asText()
                        : provider.path("baseUrl").asText();
        String url =
                endpoint.path("addressMode").asText().equals("full-url")
                        ? endpoint.path("requestUrl").asText()
                        : base.replaceAll("/$", "")
                                + (op.equals("tts") ? "/audio/speech" : "/audio/transcriptions");
        endpoint.put("requestUrl", url);
        if (!endpoint.has("timeoutMs")) endpoint.put("timeoutMs", 120000);
        var pins = modelAssets.pin(c, actor, input.path("attachments"), session);
        if (op.equals("asr")
                && (pins.size() != 1 || !pins.get(0).path("mime").asText().startsWith("audio/")))
            throw fail(400, "ASR_SINGLE_AUDIO_REQUIRED");
        if (op.equals("tts") && !pins.isEmpty()) throw fail(400, "TTS_ATTACHMENTS_UNSUPPORTED");
        var out =
                ModelConversations.object()
                        .put("operation", op)
                        .put("deploymentId", deployment)
                        .put("deploymentVersion", model.path("revision").asLong())
                        .put("providerId", providerId)
                        .put("providerVersion", provider.path("revision").asLong())
                        .put("credentialId", credentialId)
                        .put("credentialVersion", credential.path("revision").asLong())
                        .put("protocol", provider.path("protocol").asText())
                        .put("baseUrl", base)
                        .put("model", config.path("model").asText())
                        .put("input", input.path("input").asText())
                        .put("assetSessionId", session)
                        .put("parameterDefinitionVersion", resolved.version());
        out.set("capabilities", config.path("capabilities"));
        out.set("parameters", resolved.parameters());
        out.set("parameterSettings", parameters.settings());
        out.set("omittedParameters", resolved.omitted());
        out.set("endpoint", endpoint);
        out.set(
                "attachments",
                input.has("attachments")
                        ? input.get("attachments")
                        : ConfigurationStore.JSON.createArrayNode());
        out.set("assetPins", pins);
        out.putArray("messages");
        if (input.hasNonNull("promptTemplate")) {
            var rendered = template(c, actor, input.get("promptTemplate"), op);
            if (!rendered.path("renderedPrompt").asText().equals(input.path("input").asText()))
                throw fail(400, "PROMPT_RENDER_MISMATCH");
            out.setAll(rendered);
        }
        ModelSpeechProvider.validate(out);
        return out;
    }

    ObjectNode template(Connection c, Accounts.Actor a, JsonNode use, String operation)
            throws Exception {
        fields(use, "templateId", "templateVersion", "variables");
        long version = use.path("templateVersion").asLong();
        if (version < 1) throw fail(400, "PROMPT_VERSION_REQUIRED");
        var prompt = resources.get(c, a, "prompt", ModelConversations.uuid(use, "templateId"), version, false);
        boolean allowed = false;
        for (var op : prompt.path("supportedOperations"))
            if (op.asText().equals(operation)
                    || operation.equals("chat") && op.asText().equals("text")) allowed = true;
        if (!allowed) throw fail(400, "PROMPT_OPERATION_UNSUPPORTED");
        var supplied = use.path("variables");
        if (!supplied.isMissingNode() && !supplied.isObject())
            throw fail(400, "INVALID_PROMPT_VARIABLES");
        var values = ModelConversations.object();
        for (var definition : prompt.path("variables")) {
            String key = definition.path("name").asText();
            JsonNode value =
                    supplied.has(key) ? supplied.get(key) : definition.path("defaultValue");
            if (!value.isTextual()
                    || value.asText().length() > 50000
                    || definition.path("required").asBoolean() && value.asText().isBlank())
                throw fail(400, "INVALID_PROMPT_VARIABLE");
            values.set(key, value);
        }
        supplied.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!values.has(k)) throw fail(400, "UNDEFINED_PROMPT_VARIABLE");
                        });
        var matcher =
                java.util.regex.Pattern.compile("\\{\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}\\}")
                        .matcher(prompt.path("content").asText());
        var result = new StringBuffer();
        while (matcher.find())
            matcher.appendReplacement(
                    result,
                    java.util.regex.Matcher.quoteReplacement(
                            values.path(matcher.group(1)).asText()));
        matcher.appendTail(result);
        if (result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 256000)
            throw fail(400, "PROMPT_RENDER_TOO_LARGE");
        var snapshot =
                ModelConversations.object()
                        .put("promptTemplateId", use.path("templateId").asText())
                        .put("promptTemplateVersion", version)
                        .put("renderedPrompt", result.toString());
        snapshot.set("promptTemplateVariables", values);
        return snapshot;
    }
}
