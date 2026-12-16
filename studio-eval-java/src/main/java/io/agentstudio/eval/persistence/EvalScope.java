package io.agentstudio.eval.persistence;

import java.util.regex.Pattern;

/** Multi-tenant isolation scope matching studio-platform-java conventions. */
public record EvalScope(String tenantId, String spaceId, String userId) {
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9_.:@-]{1,64}$");

    public static final EvalScope DEFAULT = new EvalScope("default", "default", "operator");

    public EvalScope {
        tenantId = sanitize(tenantId, "default");
        spaceId = sanitize(spaceId, "default");
        userId = sanitize(userId, "operator");
    }

    private static String sanitize(String value, String fallback) {
        if (value == null || value.isBlank()) return fallback;
        String trimmed = value.trim();
        if (!SAFE_ID.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("INVALID_SCOPE_IDENTIFIER");
        }
        return trimmed;
    }
}
