package io.agentstudio.platform.config;

import java.util.Map;

/** Server-selected transport and execution boundary. Never inferred from a user request. */
public enum SessionMode {
    EXECUTION("execution", "execution", "exec_"),
    REQUIRED("required", "session", "sbx_"),
    OFF("off", "", "");

    public final String setting;
    public final String isolation;
    private final String prefix;

    SessionMode(String setting, String isolation, String prefix) {
        this.setting = setting;
        this.isolation = isolation;
        this.prefix = prefix;
    }

    static SessionMode configured(Map<String, String> environment) {
        String value = environment.get("STUDIO_SESSION_SANDBOX_MODE");
        if (value == null) value = PackagedDefaults.value("STUDIO_SESSION_SANDBOX_MODE");
        for (var mode : values()) if (mode.setting.equals(value)) return mode;
        throw new IllegalArgumentException("Invalid STUDIO_SESSION_SANDBOX_MODE");
    }

    public boolean scoped() { return this != OFF; }

    public boolean scopedId(String id) {
        return scoped() && id != null && id.matches(prefix + "[a-f0-9]{32}");
    }

    public static boolean anyScopedId(String id) {
        return EXECUTION.scopedId(id) || REQUIRED.scopedId(id);
    }

    private static boolean nativeId(String id) {
        return id != null && !id.isBlank() && !id.startsWith("sbx_") && !id.startsWith("exec_");
    }

    public boolean matches(String control, String runtime) {
        return scoped() ? scopedId(control) && control.equals(runtime) : nativeId(control) && nativeId(runtime);
    }

    public boolean matchesIsolation(String value) {
        return scoped() ? isolation.equals(value) : value == null;
    }
}
