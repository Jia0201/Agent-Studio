package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.agent.model.ModelPinClient;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Resolves Studio pinned model configurations (studio:<sha256>) for Pi and Google ADK runtimes
 * with the same SHA-256 integrity, platform credential broker, and endpoint checks as AgentScope.
 */
public final class PinnedModelResolver {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ModelPinClient pins;
    private final Set<String> allowedEndpoints;
    private final String isolatedModel;

    public PinnedModelResolver() {
        this(
                parseAllowedEndpoints(
                        System.getenv().getOrDefault("STUDIO_MODEL_ALLOWED_ENDPOINTS", "")),
                System::getenv);
    }

    public PinnedModelResolver(
            Set<String> allowedEndpoints, Function<String, String> env) {
        this.pins = new ModelPinClient(env);
        this.isolatedModel = null;
        this.allowedEndpoints =
                allowedEndpoints == null ? Set.of() : Set.copyOf(allowedEndpoints);
    }

    /** A single opaque model served by an injected worker callback. No URL, key or I/O. */
    public static PinnedModelResolver isolated(String modelId) {
        return new PinnedModelResolver(modelId);
    }

    private PinnedModelResolver(String modelId) {
        if (modelId == null || !modelId.matches("studio:[a-f0-9]{64}")) {
            throw new IllegalArgumentException("Invalid isolated model identifier");
        }
        isolatedModel = modelId;
        pins = null;
        allowedEndpoints = Set.of();
    }

    public static Set<String> parseAllowedEndpoints(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean supports(String modelId) {
        return isolatedModel != null ? isolatedModel.equals(modelId)
                : modelId != null && modelId.matches("studio:[a-f0-9]{64}");
    }

    public RuntimeModelConfig resolve(String modelId) {
        return resolve(modelId, false);
    }

    public RuntimeModelConfig resolve(String modelId, boolean allowHarnessProtocol) {
        return resolve(modelId, allowHarnessProtocol ? RuntimeKind.AGENTSCOPE : null);
    }

    /** Only the scoped session proxy can translate a fixed Responses endpoint for Pi or ADK. */
    public RuntimeModelConfig resolveForSession(String modelId, RuntimeKind runtime) {
        return resolve(modelId, java.util.Objects.requireNonNull(runtime));
    }

    private RuntimeModelConfig resolve(String modelId, RuntimeKind scopedRuntime) {
        if (!supports(modelId)) {
            throw new IllegalArgumentException("Invalid pinned model identifier");
        }
        if (isolatedModel != null) {
            return new RuntimeModelConfig(modelId, "isolated", "", "", "stdio",
                    Duration.ofSeconds(300), null, null, null, Map.of());
        }
        try {
            String fingerprint = modelId.substring(7);
            JsonNode config = pins.read(fingerprint);
            if (config.has("studioExecution"))
                throw new IllegalArgumentException("EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE");
            String protocol = config.has("protocol") ? config.get("protocol").asText("") : "openai-chat";
            // The direct clients append /chat/completions. Reject incompatible pins before
            // requesting any credentials, even when a caller reuses a previously compiled pin.
            String endpoint = config.path("baseUrl").asText("");
            validateEndpoint(endpoint);
            String reference = config.path("credentialRef").asText("");
            if (Set.of("openai-responses", "openai-chat-full", "anthropic").contains(protocol)) {
                boolean supported = scopedRuntime == RuntimeKind.AGENTSCOPE
                        || (scopedRuntime == RuntimeKind.PI || scopedRuntime == RuntimeKind.GOOGLE_ADK)
                                && Set.of("openai-responses", "openai-chat-full").contains(protocol);
                if (!supported || !"platform-version".equals(reference)
                        || URI.create(endpoint).getRawPath().length() <= 1)
                    throw new IllegalArgumentException("MODEL_PROTOCOL_REQUIRES_AGENTSCOPE");
            } else if (!Set.of("openai", "openai-chat").contains(protocol)) {
                throw new IllegalArgumentException("Unsupported model protocol");
            }
            String apiKey = pins.resolveCredential(fingerprint, reference, endpoint, allowedEndpoints);
            long timeoutMs = config.path("requestTimeoutMs").asLong(120_000);
            if (timeoutMs < 1000 || timeoutMs > 300_000) {
                throw new IllegalArgumentException("Invalid model request timeout");
            }
            JsonNode params = config.path("parameters");
            Double temperature =
                    params.has("temperature") && params.path("temperature").isNumber()
                            ? params.path("temperature").doubleValue()
                            : null;
            Double topP =
                    params.has("top_p") && params.path("top_p").isNumber()
                            ? params.path("top_p").doubleValue()
                            : null;
            Integer maxTokens =
                    params.has("max_tokens") && params.path("max_tokens").isInt()
                            ? params.path("max_tokens").intValue()
                            : null;
            Map<String, Object> extra = new LinkedHashMap<>();
            if (params.isObject()) {
                params.fields()
                        .forEachRemaining(
                                entry -> {
                                    String k = entry.getKey();
                                    if (!Set.of("temperature", "top_p", "max_tokens").contains(k)) {
                                        extra.put(k, JSON.convertValue(entry.getValue(), Object.class));
                                    }
                                });
            }
            extra.remove("studioKnowledge");
            if (config.has("studioKnowledge")) extra.put("studioKnowledge", true);
            return new RuntimeModelConfig(
                    modelId,
                    config.path("modelName").asText(""),
                    endpoint,
                    apiKey,
                    protocol,
                    Duration.ofMillis(timeoutMs),
                    temperature,
                    topP,
                    maxTokens,
                    extra);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Pinned model configuration unavailable");
        }
    }

    private void validateEndpoint(String endpoint) throws Exception {
        URI uri = URI.create(endpoint);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null
                || !Set.of("http", "https").contains(scheme)
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Invalid model endpoint URI");
        }
        if (allowedEndpoints.contains(endpoint)) {
            return;
        }
        if (!"https".equals(scheme)) {
            throw new IllegalArgumentException("Public model endpoints must use HTTPS");
        }
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            if (addr.isAnyLocalAddress()
                    || addr.isLoopbackAddress()
                    || addr.isLinkLocalAddress()
                    || addr.isSiteLocalAddress()
                    || addr.isMulticastAddress()) {
                throw new IllegalArgumentException("Private network model endpoint denied");
            }
        }
    }
}
