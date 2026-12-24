package io.agentstudio.observability.security;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import io.agentstudio.observability.config.ObservabilityProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Additional proof on top of an authenticated ingest binding or signed read scope. */
public final class TurnAccess {
    static final String HEADER = "X-Studio-Turn-Signature";

    private TurnAccess() {}

    static void validate(ObservabilityProperties properties) {
        String turn = properties.getTurnSecret();
        String proxy = properties.getProxySecret();
        if (!turn.isEmpty() && (turn.getBytes(UTF_8).length < 32
                || (proxy != null && turn.equals(proxy.strip())))) {
            throw new IllegalArgumentException(
                    "STUDIO_OBS_TURN_SECRET requires an independent key of at least 32 bytes");
        }
    }

    static boolean matches(ObservabilityProperties properties, HttpServletRequest request, String canonical) {
        String secret = properties.getTurnSecret();
        if (secret.isEmpty()) return false;
        var values = Collections.list(request.getHeaders(HEADER));
        if (values.size() != 1 || values.get(0).length() != 64) return false;
        String expected = ScopeSecurityFilter.hmacSha256Hex(secret.getBytes(UTF_8), "studio-obs-turn-v1\n" + canonical);
        return MessageDigest.isEqual(expected.getBytes(US_ASCII), values.get(0).getBytes(US_ASCII));
    }

    /** Verify exactly the bytes received, before the controller parses the envelope. */
    public static boolean verifyIngest(ObservabilityProperties properties, HttpServletRequest request, byte[] rawBody) {
        if (request.getHeader(HEADER) == null) return false;
        RequestScope scope = RequestScope.current();
        String uri = request.getRequestURI();
        String path = (uri != null && uri.length() > 1 && uri.endsWith("/")) ? uri.substring(0, uri.length() - 1) : uri;
        if (!scope.readOnlySigned() && scope.hasPermission("ingest")
                && request.getHeader("Authorization") != null
                && "POST".equals(request.getMethod()) && "/v1/spans".equals(path)
                && request.getQueryString() == null && rawBody != null) {
            try {
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawBody));
                String canonical = String.join("\n", "POST", "/v1/spans", scope.tenantId(), scope.workspaceId(), digest);
                if (matches(properties, request, canonical)) return true;
            } catch (NoSuchAlgorithmException unavailable) {
                throw new IllegalStateException("Turn preview digest unavailable", unavailable);
            }
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "INVALID_TURN_SIGNATURE");
    }
}
