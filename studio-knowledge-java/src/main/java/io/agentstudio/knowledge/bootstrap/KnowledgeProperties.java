package io.agentstudio.knowledge.bootstrap;

import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Only the knowledge service's own settings cross the boundary into the operations layer. */
final class KnowledgeProperties {
    private static final Set<String> KEYS =
            Set.of(
                    "STUDIO_ENV",
                    "STUDIO_KNOWLEDGE_PORT",
                    "STUDIO_KNOWLEDGE_BIND",
                    "STUDIO_KNOWLEDGE_SERVICE_TOKEN",
                    "STUDIO_KNOWLEDGE_WORKERS",
                    "STUDIO_KNOWLEDGE_QUEUE",
                    "STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS",
                    "STUDIO_PLATFORM_RESOURCE_URL",
                    "STUDIO_KNOWLEDGE_ES_URL",
                    "STUDIO_KNOWLEDGE_ES_USER",
                    "STUDIO_KNOWLEDGE_ES_PASSWORD",
                    "STUDIO_KNOWLEDGE_ES_API_KEY",
                    "STUDIO_KNOWLEDGE_ES_CA_FILE",
                    "STUDIO_KNOWLEDGE_ES_CERT_FILE",
                    "STUDIO_KNOWLEDGE_ES_INDEX_PREFIX",
                    "STUDIO_KNOWLEDGE_ES_CONNECT_TIMEOUT_MS",
                    "STUDIO_KNOWLEDGE_ES_TIMEOUT_MS",
                    "STUDIO_KNOWLEDGE_ES_MAX_RESPONSE_BYTES");

    private final Map<String, String> configuration;
    private final int port;

    KnowledgeProperties(ConfigurableEnvironment environment) {
        // Spring sources are already ordered highest priority first. Read them directly to
        // preserve literal password characters, including ${...} and leading/trailing spaces.
        var values = new HashMap<String, String>();
        for (var source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> properties)) continue;
            for (String key : KEYS) {
                if (values.containsKey(key)) continue;
                Object value = properties.getProperty(key);
                if (value != null) values.put(key, value.toString());
            }
        }
        String origin = values.getOrDefault("STUDIO_PLATFORM_RESOURCE_URL", "");
        checkPlatformOrigin(origin);
        if (origin.endsWith("/"))
            values.put("STUDIO_PLATFORM_RESOURCE_URL", origin.substring(0, origin.length() - 1));
        configuration = Map.copyOf(values);
        if (!token().matches("[A-Za-z0-9_-]{32,128}")) throw invalid("STUDIO_KNOWLEDGE_SERVICE_TOKEN");
        if (!bind().matches("[A-Za-z0-9.:-]{1,253}")) throw invalid("STUDIO_KNOWLEDGE_BIND");
        port = number("STUDIO_KNOWLEDGE_PORT", 1, 65535);
        number("STUDIO_KNOWLEDGE_WORKERS", 1, 64);
        number("STUDIO_KNOWLEDGE_QUEUE", 1, 4096);
        number("STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS", 1, 900_000);
        String profile = configuration.get("STUDIO_ENV");
        if (profile != null && !Set.of("development", "test", "production").contains(profile))
            throw invalid("STUDIO_ENV");
        String[] active = environment.getActiveProfiles();
        if (active.length != 1 || !active[0].equals(profile == null ? "default" : profile))
            throw new IllegalArgumentException("Spring profile conflicts with STUDIO_ENV");
    }

    private int number(String key, int min, int max) {
        String raw = configuration.getOrDefault(key, "");
        if (!raw.matches("[0-9]{1,9}")) throw invalid(key);
        int value = Integer.parseInt(raw);
        if (value < min || value > max) throw invalid(key);
        return value;
    }

    private static IllegalArgumentException invalid(String key) {
        return new IllegalArgumentException("Invalid " + key);
    }

    private static void checkPlatformOrigin(String raw) {
        String key = "STUDIO_PLATFORM_RESOURCE_URL";
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException malformed) {
            throw invalid(key);
        }
        if (uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || uri.getRawAuthority().endsWith(":")
                || uri.getPort() == 0
                || uri.getPort() > 65535
                || !Set.of("", "/").contains(uri.getRawPath())
                || !("https".equals(uri.getScheme())
                        || ("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()))))
            throw invalid(key);
    }

    Map<String, String> configuration() {
        return configuration;
    }

    String token() {
        return configuration.getOrDefault("STUDIO_KNOWLEDGE_SERVICE_TOKEN", "");
    }

    String bind() {
        return configuration.getOrDefault("STUDIO_KNOWLEDGE_BIND", "");
    }

    int port() {
        return port;
    }

    @Override
    public String toString() {
        return "KnowledgeProperties[port=" + port + "]";
    }
}
