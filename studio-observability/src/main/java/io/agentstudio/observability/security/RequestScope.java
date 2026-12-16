package io.agentstudio.observability.security;

import java.util.Set;

/**
 * Immutable authenticated workspace scope bound to the current HTTP request thread.
 * No default fallback tenant is ever created outside explicit security verification.
 */
public record RequestScope(
        String tenantId,
        String workspaceId,
        String subjectId,
        Set<String> permissions,
        boolean readOnlySigned) {

    private static final ThreadLocal<RequestScope> CURRENT = new ThreadLocal<>();

    public boolean hasPermission(String perm) {
        return permissions != null && permissions.contains(perm);
    }

    public static RequestScope current() {
        RequestScope scope = CURRENT.get();
        if (scope == null) {
            throw new IllegalStateException("OBSERVABILITY_SCOPE_UNBOUND");
        }
        return scope;
    }

    public static void bind(RequestScope scope) {
        CURRENT.set(scope);
    }

    public static void clear() {
        CURRENT.remove();
    }
}
