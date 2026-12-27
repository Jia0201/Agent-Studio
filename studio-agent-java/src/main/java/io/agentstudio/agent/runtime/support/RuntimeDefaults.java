package io.agentstudio.agent.runtime.support;

import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/** Reads packaged non-secret defaults from classpath:/runtime/application.yaml. */
public final class RuntimeDefaults {
    private static final String RESOURCE = "/runtime/application.yaml";
    private static final Map<String, String> VALUES = load();

    private RuntimeDefaults() {}

    public static String value(String key, String fallback) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env.trim();
        String packaged = VALUES.get(key);
        return packaged != null && !packaged.isBlank() ? packaged : fallback;
    }

    public static int number(Map<String, String> environment, String key, int minimum, int maximum) {
        String raw = environment.get(key);
        if (raw == null) raw = value(key, "");
        if (raw.matches("[0-9]{1,9}")) {
            int n = Integer.parseInt(raw);
            if (n >= minimum && n <= maximum) return n;
        }
        throw new IllegalArgumentException("Invalid " + key);
    }

    private static Map<String, String> load() {
        try (InputStream in = RuntimeDefaults.class.getResourceAsStream(RESOURCE)) {
            if (in == null) return Map.of();
            Object loaded = new Yaml().load(in);
            if (!(loaded instanceof Map<?, ?> map)) return Map.of();
            Map<String, String> out = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                if (k != null && v != null) out.put(k.toString(), v.toString().trim());
            });
            return Map.copyOf(out);
        } catch (Exception ignored) {
            return Map.of();
        }
    }
}
