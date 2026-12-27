package io.agentstudio.agent.model;

import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentstudio.agent.runtime.support.ModelPinClient;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.strategy.StrategyModel;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

/** Official ModelProvider SPI only: ReAct, tools, state and events stay in the official Service. */
public final class PinnedModelProvider implements ModelProvider {
    private final ModelPinClient pins;
    private final Set<String> allowedEndpoints;

    public PinnedModelProvider() {
        this(
                Set.of(
                        System.getenv()
                                .getOrDefault("STUDIO_MODEL_ALLOWED_ENDPOINTS", "")
                                .split(",")),
                System::getenv);
    }

    PinnedModelProvider(
            Set<String> allowedEndpoints, Function<String, String> credentials) {
        this.pins = new ModelPinClient(credentials);
        this.allowedEndpoints = Set.copyOf(allowedEndpoints);
    }

    @Override
    public String providerId() {
        return "studio";
    }

    @Override
    public boolean supports(String modelId) {
        return modelId != null && modelId.matches("studio:[a-f0-9]{64}");
    }

    static URI resolverOrigin(String configured, String trustedOrigin) {
        return ModelPinClient.resolverOrigin(configured, trustedOrigin);
    }

    @Override
    public Model create(String modelId) {
        if (!supports(modelId))
            throw new IllegalArgumentException("Invalid pinned model identifier");
        try {
            String fingerprint = modelId.substring(7);
            var config = pins.read(fingerprint);
            String endpoint = config.path("baseUrl").asText();
            String reference = config.path("credentialRef").asText();
            String protocol = config.path("protocol").asText("openai-chat");
            boolean exact = switch (protocol) {
                case "openai-chat-full", "openai-responses", "anthropic" -> true;
                case "openai", "openai-chat" -> false;
                default -> throw new IllegalArgumentException("Unsupported pinned model protocol");
            };
            if (exact && (!"platform-version".equals(reference)
                    || URI.create(endpoint).getRawPath().length() <= 1))
                throw new IllegalArgumentException("Invalid full model endpoint");
            String key = pins.resolveCredential(fingerprint, reference, endpoint, allowedEndpoints);
            long timeoutMs = config.path("requestTimeoutMs").asLong(120000);
            if (timeoutMs < 1000 || timeoutMs > 300000)
                throw new IllegalArgumentException("Invalid model request timeout");
            var timeout = Duration.ofMillis(timeoutMs);
            var transport = PinnedModelTransport.create(endpoint, allowedEndpoints, timeout);
            var options =
                    GenerateOptions.builder()
                            .executionConfig(
                                    io.agentscope.core.model.ExecutionConfig.builder()
                                            .timeout(timeout)
                                            .maxAttempts(1)
                                            .build());
            var parameters = config.path("parameters");
            if (parameters.has("temperature"))
                options.temperature(parameters.path("temperature").doubleValue());
            if (parameters.has("top_p")) options.topP(parameters.path("top_p").doubleValue());
            if (parameters.has("top_k")) {
                // The OpenAI SDK adapter serializes extra body fields, not GenerateOptions.topK.
                options.additionalBodyParam("top_k", OpenAiCompatibleClient.checkedTopK(
                        protocol, parameters.get("top_k").numberValue()));
            }
            if (parameters.has("max_tokens"))
                options.maxTokens(parameters.path("max_tokens").intValue());
            var defaults = options.build();
            var model = OpenAIChatModel.builder()
                    .modelName(config.path("modelName").asText())
                    .baseUrl(endpoint)
                    .apiKey(key)
                    .stream(true)
                    .httpTransport(new KnowledgeTransport(exact
                            ? new PinnedEndpointTransport(
                                    transport, endpoint, key, protocol)
                            : transport, pins, config.has("studioKnowledge") ? fingerprint : null,
                            PinnedModelResolver.inputLimit(config)))
                    .generateOptions(defaults)
                    .build();
            // ExecutionMiddleware recognizes StrategyModel at the outermost level.
            var singleAttempt = new SingleAttemptModel(model);
            return config.has("studioExecution")
                    ? new StrategyModel(singleAttempt, config.get("studioExecution"), timeoutMs, defaults.getMaxTokens())
                    : singleAttempt;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Pinned model configuration unavailable");
        }
    }
}
