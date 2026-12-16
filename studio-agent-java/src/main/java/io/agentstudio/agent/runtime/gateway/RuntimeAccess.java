package io.agentstudio.agent.runtime.gateway;

import com.sun.net.httpserver.Headers;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Platform-only runtime requests use separate control and data credentials. */
final class RuntimeAccess {
    private final byte[] control;
    private final byte[] data;

    private RuntimeAccess(String control, String data) {
        this.control = control == null ? null : ("Bearer " + control).getBytes(StandardCharsets.US_ASCII);
        this.data = data == null ? null : data.getBytes(StandardCharsets.US_ASCII);
    }

    static RuntimeAccess load(String host, Map<String, String> env) {
        String control = env.get("STUDIO_AGENT_RUNTIME_TOKEN");
        String data = env.get("STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN");
        String profile = env.getOrDefault("STUDIO_ENV", "development").strip().toLowerCase(Locale.ROOT);
        boolean local = Set.of("localhost", "127.0.0.1", "::1").contains(host)
                && Set.of("development", "test", "dev", "local").contains(profile);
        // A local process without credentials can only serve health and the public catalogue.
        if (local && control == null && data == null) return new RuntimeAccess(null, null);
        if (control == null || data == null || !control.matches("[!-~]{32,4096}")
                || !data.matches("[!-~]{32,4096}") || control.equals(data)) {
            throw new IllegalArgumentException("Two distinct runtime service credentials required");
        }
        for (String key : Set.of("STUDIO_AGENT_AGENTSCOPE_TOKEN", "BUILDER_INTERNAL_TOKEN", "STUDIO_PLATFORM_RESOURCE_TOKEN")) {
            String upstream = env.get(key);
            if (control.equals(upstream) || data.equals(upstream))
                throw new IllegalArgumentException("Runtime credentials must not be reused by upstream services");
        }
        return new RuntimeAccess(control, data);
    }

    boolean authorized(Headers headers, boolean internal) {
        if (headers.containsKey("Origin") || headers.containsKey("Sec-Fetch-Mode")) return false;
        if (internal) {
            String owner = unique(headers, "X-Builder-Internal-User");
            return !headers.containsKey("Authorization") && matches(data, unique(headers, "X-Builder-Internal-Token"))
                    && owner != null && owner.matches("namespace:[a-zA-Z0-9_-]{1,128}:[a-zA-Z0-9_-]{1,128}");
        }
        return !headers.containsKey("X-Builder-Internal-Token") && !headers.containsKey("X-Builder-Internal-User")
                && matches(control, unique(headers, "Authorization"));
    }

    private static boolean matches(byte[] expected, String supplied) {
        return expected != null && supplied != null
                && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static String unique(Headers headers, String name) {
        var values = headers.get(name);
        return values == null || values.size() != 1 ? null : values.get(0);
    }

    static boolean validScope(Map<String, String> query) {
        return query.getOrDefault("tenant", "").matches("[a-zA-Z0-9_-]{1,128}")
                && query.getOrDefault("namespace", "").matches("[a-zA-Z0-9_-]{1,128}");
    }

    static boolean owns(RuntimeChatSession session, Map<String, String> query) {
        return session != null && session.tenant().equals(query.get("tenant"))
                && session.namespace().equals(query.get("namespace"));
    }

    static boolean owns(RuntimeChatSession session, Headers headers) {
        return session != null && ("namespace:" + session.tenant() + ":" + session.namespace())
                .equals(unique(headers, "X-Builder-Internal-User"));
    }
}
