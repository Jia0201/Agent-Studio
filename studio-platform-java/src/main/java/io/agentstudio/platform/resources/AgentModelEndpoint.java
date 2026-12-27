package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;

/** The same immutable deployment route is checked at compilation and credential issuance. */
public record AgentModelEndpoint(String url, String protocol) {
    private static String adapter(JsonNode provider, JsonNode config) {
        return config.at("/endpointConfig/chat/adapter").asText(provider.path("protocol").asText());
    }

    public static boolean supports(JsonNode provider, JsonNode config) {
        String adapter = adapter(provider, config);
        return "openai".equals(adapter) || "openai-responses".equals(adapter)
                || "anthropic".equals(adapter);
    }

    public static boolean supportsChat(JsonNode provider, JsonNode config) {
        if (!supports(provider, config)) return false;
        for (var operation : config.at("/capabilities/operations"))
            if ("chat".equals(operation.asText())) return true;
        return false;
    }

    /** Protocol recorded in a supported chat pin, independent of any credential or URL. */
    public static String pinProtocol(JsonNode provider, JsonNode config) {
        String adapter = adapter(provider, config);
        if ("openai-responses".equals(adapter) || "anthropic".equals(adapter)) return adapter;
        // Legacy Chat pins use a base address and have no protocol field. Keep their hash stable.
        return "full-url".equals(config.at("/endpointConfig/chat/addressMode").asText())
                ? "openai-chat-full" : null;
    }

    static AgentModelEndpoint resolve(Resources resources, JsonNode provider, JsonNode config) {
        var endpoint = config.at("/endpointConfig/chat");
        if (!supports(provider, config)) {
            throw fail(
                    422,
                    endpoint.hasNonNull("adapter")
                            ? "AGENT_MODEL_ADAPTER_UNSUPPORTED"
                            : "AGENT_MODEL_PROTOCOL_UNSUPPORTED");
        }
        if (!supportsChat(provider, config)) throw fail(422, "AGENT_CHAT_MODEL_REQUIRED");
        String mode = endpoint.path("addressMode").asText("inherit");
        String providerUrl = provider.path("baseUrl").asText();
        String protocol = pinProtocol(provider, config);
        String url =
                switch (mode) {
                    case "inherit" -> providerUrl;
                    case "model-base" -> endpoint.path("baseUrlOverride").asText();
                    case "full-url" -> endpoint.path("requestUrl").asText();
                    default -> throw fail(422, "AGENT_FULL_URL_ENDPOINT_UNSUPPORTED");
                };
        resources.modelEndpoint(url);
        if ("full-url".equals(mode)) {
            if (URI.create(url).getRawPath().length() < 2)
                throw fail(422, "AGENT_FULL_URL_ENDPOINT_UNSUPPORTED");
        } else if ("openai-responses".equals(protocol) || "anthropic".equals(protocol)) {
            String suffix = "anthropic".equals(protocol) ? "/messages" : "/responses";
            url = url.replaceAll("/+$", "") + suffix;
            resources.modelEndpoint(url);
        }
        return new AgentModelEndpoint(url, protocol);
    }

    boolean matches(JsonNode pin) {
        if (!url.equals(pin.path("baseUrl").asText())) return false;
        String actual = pin.path("protocol").asText("");
        return protocol == null
                ? actual.isEmpty() || "openai-chat".equals(actual) || "openai".equals(actual)
                : protocol.equals(actual);
    }
}
