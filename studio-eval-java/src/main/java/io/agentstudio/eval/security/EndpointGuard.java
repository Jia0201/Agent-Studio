package io.agentstudio.eval.security;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * Validates outbound HTTP/HTTPS endpoints before making network requests.
 * Rejects URL userinfo, query parameters, fragments, and cleartext off-loopback credential transport.
 */
public final class EndpointGuard {
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "::1", "[::1]");

    private EndpointGuard() {}

    public static boolean isValidEndpoint(String rawUrl, boolean carriesCredential) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > 512) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return false;
            String host = uri.getHost();
            if (host == null || host.isBlank() || uri.getPort() == 0 || uri.getPort() > 65535) return false;
            if (uri.getRawUserInfo() != null) return false;
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
            if (carriesCredential && scheme.equals("http") && !LOOPBACK.contains(host.toLowerCase(Locale.ROOT))) {
                return false;
            }
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
