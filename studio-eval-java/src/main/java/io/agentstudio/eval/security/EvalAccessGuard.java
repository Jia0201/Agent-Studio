package io.agentstudio.eval.security;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Defensive HTTP access boundary:
 * - If STUDIO_EVAL_AUTH_TOKEN_SHA256 is set, requires constant-time SHA-256 Bearer match.
 * - Otherwise (local development), restricts access strictly to loopback peers without
 *   Forwarded / X-Forwarded-For spoofing headers.
 */
public final class EvalAccessGuard {
    private static final Pattern BEARER =
            Pattern.compile("(?i)^Bearer\\s+([a-zA-Z0-9._~+/-]+=*)$");

    private final byte[] expectedDigest;
    private final Set<InetAddress> ingress;

    public EvalAccessGuard(String expectedSha256Hex) {
        this(expectedSha256Hex, false, "");
    }

    public EvalAccessGuard(String expectedSha256Hex, boolean production, String addresses) {
        var peers = new HashSet<InetAddress>();
        if (!addresses.isBlank()) {
            for (var field : addresses.split(",", -1)) {
                String ip = field.strip();
                if (!ip.matches("(?:[0-9]{1,3}[.]){3}[0-9]{1,3}")
                        && !(ip.contains(":") && ip.matches("[a-fA-F0-9:]+")))
                    throw new IllegalArgumentException("An exact ingress address is required");
                try {
                    InetAddress peer = InetAddress.getByName(ip);
                    if (peer.isAnyLocalAddress() || peer.isMulticastAddress())
                        throw new IllegalArgumentException("Invalid ingress address");
                    peers.add(peer);
                } catch (java.net.UnknownHostException error) {
                    throw new IllegalArgumentException("Invalid ingress address");
                }
            }
        }
        this.ingress = Set.copyOf(peers);
        if (expectedSha256Hex == null || expectedSha256Hex.isBlank()) {
            if (production) throw new IllegalArgumentException("Evaluation service authentication required");
            this.expectedDigest = null;
        } else {
            String clean = expectedSha256Hex.trim().toLowerCase();
            if (!clean.matches("^[0-9a-f]{64}$")) {
                throw new IllegalArgumentException("STUDIO_EVAL_AUTH_TOKEN_SHA256 must be 64 hex chars");
            }
            this.expectedDigest = HexFormat.of().parseHex(clean);
        }
    }

    public boolean hasServiceAuthentication() {
        return expectedDigest != null;
    }

    public boolean isAuthorized(HttpExchange exchange) {
        String path = exchange.getRequestURI().getPath();
        if ("GET".equals(exchange.getRequestMethod()) && ("/healthz".equals(path) || "/readyz".equals(path))) {
            return true;
        }
        Headers headers = exchange.getRequestHeaders();
        if (expectedDigest != null) {
            var remote = exchange.getRemoteAddress();
            if (remote == null || remote.getAddress() == null || !trusted(remote.getAddress(), headers))
                return false;
            List<String> auth = headers.get("Authorization");
            if (auth == null || auth.size() != 1) return false;
            Matcher m = BEARER.matcher(auth.get(0).trim());
            if (!m.matches()) return false;
            byte[] actual = sha256Bytes(m.group(1));
            return MessageDigest.isEqual(expectedDigest, actual);
        }
        // Loopback-only fallback in local development; reject forwarded spoofing headers
        if (headers.containsKey("Forwarded") || headers.containsKey("X-Forwarded-For")) {
            return false;
        }
        if (exchange.getRemoteAddress() == null || exchange.getRemoteAddress().getAddress() == null) {
            return false;
        }
        InetAddress addr = exchange.getRemoteAddress().getAddress();
        return addr.isLoopbackAddress();
    }

    /** Authenticated previews use the same explicit server-side scope as production. */
    boolean trusted(InetAddress peer, Headers headers) {
        if (!peer.isLoopbackAddress() && !ingress.contains(peer)) return false;
        if (headers.containsKey("Origin") || headers.containsKey("Forwarded")
                || headers.containsKey("X-Forwarded-For")) return false;
        for (String key : List.of("X-Studio-Tenant-Id", "X-Studio-Space-Id", "X-Studio-User-Id")) {
            var values = headers.get(key);
            if (values == null || values.size() != 1 || !values.get(0).matches("[A-Za-z0-9_.:@-]{1,64}"))
                return false;
        }
        return true;
    }

    public static byte[] sha256Bytes(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(raw.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String sha256Hex(String raw) {
        return HexFormat.of().formatHex(sha256Bytes(raw));
    }
}
