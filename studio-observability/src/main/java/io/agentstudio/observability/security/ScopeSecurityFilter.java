package io.agentstudio.observability.security;

import io.agentstudio.observability.config.ObservabilityProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Enforces workspace-scoped authentication, HMAC-SHA256 platform proxy verification,
 * request payload size limits, and strict response scope headers.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ScopeSecurityFilter extends OncePerRequestFilter {
    private static final Pattern ID_PATTERN = Pattern.compile("^[A-Za-z0-9_.:@-]{1,64}$");
    private static final Pattern DIGEST_PATTERN = Pattern.compile("^[a-f0-9]{64}$");
    private static final Pattern NONCE_PATTERN = Pattern.compile("^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$");
    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile("^[0-9]{10}$");
    private static final Pattern BEARER_PATTERN = Pattern.compile("^Bearer ([a-zA-Z0-9._~+/-]+=*)$", Pattern.CASE_INSENSITIVE);
    private static final Set<String> VALID_PERMISSIONS = Set.of("read", "ingest", "admin");
    private static final Set<String> INGEST_PATHS = Set.of(
            "/v1/traces", "/v1/logs", "/v1/metrics", "/v1/spans",
            "/v1/ingest/studio-events", "/v1/evaluations");
    private static final List<String> PROXY_HEADERS = List.of(
            "X-Studio-Tenant", "X-Studio-Workspace", "X-Studio-Subject",
            "X-Studio-Timestamp", "X-Studio-Nonce", "X-Studio-Signature");
    private static final Set<String> LOOPBACK_ADDRS = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost");
    private static final int MAX_NONCES = 65_536;

    private final ObservabilityProperties properties;
    private final Map<String, RequestScope> principals;
    private final byte[] proxySecret;
    private final boolean authEnforced;
    private final Map<String, Long> usedNonces = new ConcurrentHashMap<>();

    public ScopeSecurityFilter(ObservabilityProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        TurnAccess.validate(properties);
        Map<String, RequestScope> loaded = new HashMap<>();
        if (properties.getPrincipalsFile() != null && !properties.getPrincipalsFile().isBlank()) {
            loaded.putAll(loadPrincipals(properties.getPrincipalsFile(), objectMapper));
        }
        if (properties.getIngestTokenSha256() != null && !properties.getIngestTokenSha256().isBlank()) {
            String digest = properties.getIngestTokenSha256().trim().toLowerCase();
            if (!DIGEST_PATTERN.matcher(digest).matches()) {
                throw new IllegalArgumentException("Invalid STUDIO_OBS_INGEST_TOKEN_SHA256 format");
            }
            String tenant = properties.getIngestTokenTenant();
            String workspace = properties.getIngestTokenWorkspace();
            Set<String> perms = properties.parsedIngestTokenPermissions();
            if (!ID_PATTERN.matcher(tenant).matches()
                    || !ID_PATTERN.matcher(workspace).matches()
                    || !VALID_PERMISSIONS.containsAll(perms)) {
                throw new IllegalArgumentException("Invalid STUDIO_OBS_INGEST_TOKEN scope or permissions");
            }
            loaded.putIfAbsent(digest, new RequestScope(tenant, workspace, "ingest-service", perms, false));
        }
        this.principals = Collections.unmodifiableMap(loaded);

        String secretStr = properties.getProxySecret() == null ? "" : properties.getProxySecret();
        if (!secretStr.isEmpty() && secretStr.trim().getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("STUDIO_OBS_PROXY_SECRET must have at least 32 bytes");
        }
        this.proxySecret = secretStr.isEmpty() ? new byte[0] : secretStr.getBytes(StandardCharsets.UTF_8);
        this.authEnforced = !this.principals.isEmpty() || this.proxySecret.length > 0;
        if (properties.isProduction() && !this.authEnforced) {
            throw new IllegalStateException("Production observability requires STUDIO_OBS_PRINCIPALS_FILE or STUDIO_OBS_PROXY_SECRET");
        }
    }

    private static Map<String, RequestScope> loadPrincipals(String filePath, ObjectMapper objectMapper) {
        try {
            String raw = Files.readString(Path.of(filePath), StandardCharsets.UTF_8);
            List<Map<String, Object>> entries = objectMapper.readValue(raw, new TypeReference<>() {});
            if (entries == null || entries.isEmpty()) {
                throw new IllegalArgumentException("Invalid STUDIO_OBS_PRINCIPALS_FILE");
            }
            Map<String, RequestScope> result = new HashMap<>();
            for (Map<String, Object> entry : entries) {
                if (entry == null || !entry.keySet().equals(Set.of("token_sha256", "tenant_id", "workspace_id", "subject_id", "permissions"))) {
                    throw new IllegalArgumentException("Invalid STUDIO_OBS_PRINCIPALS_FILE");
                }
                String digest = asNonNullString(entry.get("token_sha256"));
                String tenant = asNonNullString(entry.get("tenant_id"));
                String workspace = asNonNullString(entry.get("workspace_id"));
                String subject = asNonNullString(entry.get("subject_id"));
                if (!DIGEST_PATTERN.matcher(digest).matches()
                        || result.containsKey(digest)
                        || !ID_PATTERN.matcher(tenant).matches()
                        || !ID_PATTERN.matcher(workspace).matches()
                        || !ID_PATTERN.matcher(subject).matches()) {
                    throw new IllegalArgumentException("Invalid STUDIO_OBS_PRINCIPALS_FILE");
                }
                Object permsObj = entry.get("permissions");
                if (!(permsObj instanceof List<?> permList) || permList.isEmpty()) {
                    throw new IllegalArgumentException("Invalid STUDIO_OBS_PRINCIPALS_FILE");
                }
                Set<String> perms = new HashSet<>();
                for (Object item : permList) {
                    if (!(item instanceof String s) || !VALID_PERMISSIONS.contains(s) || !perms.add(s)) {
                        throw new IllegalArgumentException("Invalid STUDIO_OBS_PRINCIPALS_FILE");
                    }
                }
                result.put(digest, new RequestScope(tenant, workspace, subject, Collections.unmodifiableSet(perms), false));
            }
            return result;
        } catch (RuntimeException | IOException ex) {
            // Never include file content or digests in startup errors.
            throw new IllegalArgumentException("Invalid STUDIO_OBS_PRINCIPALS_FILE");
        }
    }

    private static String asNonNullString(Object value) {
        if (!(value instanceof String s)) {
            throw new IllegalArgumentException("Invalid STUDIO_OBS_PRINCIPALS_FILE");
        }
        return s;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String path = normalizePath(request.getRequestURI());
        if ("/healthz".equals(path) || "/readyz".equals(path)) {
            response.setHeader("Cache-Control", "no-store");
            filterChain.doFilter(request, response);
            return;
        }

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        long contentLength = request.getContentLengthLong();
        if (contentLength > properties.getMaxRequestBytes()) {
            writeError(response, 413, "REQUEST_TOO_LARGE", false);
            return;
        }

        RequestScope identity = identify(request, path);
        if (identity == null) {
            writeError(response, 401, "UNAUTHORIZED", true);
            return;
        }

        if (authEnforced) {
            String required = requiredPermission(request.getMethod(), path);
            if (required == null || !identity.hasPermission(required)) {
                writeError(response, 403, "FORBIDDEN", false);
                return;
            }
        }

        boolean hasBearer = hasHeader(request, "Authorization");
        if (!checkScopePrecondition(request, identity, authEnforced && hasBearer)) {
            writeError(response, 403, "SCOPE_MISMATCH", false);
            return;
        }

        response.setHeader("Cache-Control", "private, no-store");
        if ("GET".equalsIgnoreCase(request.getMethod())) {
            response.setHeader("X-Studio-Tenant", identity.tenantId());
            response.setHeader("X-Studio-Workspace", identity.workspaceId());
            if (identity.readOnlySigned() || Set.of("read").equals(identity.permissions())) {
                response.setHeader("X-Studio-Read-Only", "1");
            }
        }

        RequestScope.bind(identity);
        try {
            HttpServletRequest bounded = new BoundedRequestWrapper(request, properties.getMaxRequestBytes());
            filterChain.doFilter(bounded, response);
        } catch (PayloadTooLargeException tooLarge) {
            if (!response.isCommitted()) {
                writeError(response, 413, "REQUEST_TOO_LARGE", false);
            }
        } finally {
            RequestScope.clear();
        }
    }

    private RequestScope identify(HttpServletRequest request, String normalizedPath) {
        boolean turnSigned = hasHeader(request, TurnAccess.HEADER);
        if (!authEnforced) {
            if (turnSigned) return null;
            String remote = request.getRemoteAddr();
            if (remote != null
                    && LOOPBACK_ADDRS.contains(remote)
                    && request.getHeader("Forwarded") == null
                    && request.getHeader("X-Forwarded-For") == null) {
                return new RequestScope("local", "local", "local", VALID_PERMISSIONS, false);
            }
            return null;
        }

        boolean hasAnyProxyHeader = PROXY_HEADERS.stream().anyMatch(h -> hasHeader(request, h));
        List<String> authHeaders = headerList(request, "Authorization");
        if (hasAnyProxyHeader) {
            if (!authHeaders.isEmpty() || proxySecret.length == 0 || !"GET".equalsIgnoreCase(request.getMethod())) {
                return null;
            }
            for (String h : PROXY_HEADERS) {
                if (headerList(request, h).size() != 1) {
                    return null;
                }
            }
            return verifySignedRead(request);
        }

        // Only direct span ingestion may carry a turn signature on a Bearer request.
        // The controller verifies its body digest before accepting any preview.
        if (turnSigned && !("POST".equals(request.getMethod()) && "/v1/spans".equals(normalizedPath))) {
            return null;
        }
        if (authHeaders.size() != 1) {
            return null;
        }
        Matcher matcher = BEARER_PATTERN.matcher(authHeaders.get(0));
        if (!matcher.matches()) {
            return null;
        }
        String digest = sha256Hex(matcher.group(1));
        for (Map.Entry<String, RequestScope> entry : principals.entrySet()) {
            if (MessageDigest.isEqual(
                    entry.getKey().getBytes(StandardCharsets.US_ASCII),
                    digest.getBytes(StandardCharsets.US_ASCII))) {
                return entry.getValue();
            }
        }
        return null;
    }

    private RequestScope verifySignedRead(HttpServletRequest request) {
        String tenant = request.getHeader("X-Studio-Tenant");
        String workspace = request.getHeader("X-Studio-Workspace");
        String subject = request.getHeader("X-Studio-Subject");
        String timestamp = request.getHeader("X-Studio-Timestamp");
        String nonce = request.getHeader("X-Studio-Nonce");
        String signature = request.getHeader("X-Studio-Signature");

        if (!ID_PATTERN.matcher(tenant).matches()
                || !ID_PATTERN.matcher(workspace).matches()
                || !ID_PATTERN.matcher(subject).matches()
                || !TIMESTAMP_PATTERN.matcher(timestamp).matches()
                || !NONCE_PATTERN.matcher(nonce).matches()
                || !DIGEST_PATTERN.matcher(signature).matches()) {
            return null;
        }

        long now = Instant.now().getEpochSecond();
        long ts = Long.parseLong(timestamp);
        if (Math.abs(now - ts) > 60) {
            return null;
        }

        String rawPath = request.getRequestURI();
        String rawQuery = request.getQueryString() == null ? "" : request.getQueryString();
        if (rawPath == null || rawPath.isEmpty()
                || rawPath.indexOf('\n') >= 0 || rawPath.indexOf('\r') >= 0
                || rawQuery.indexOf('\n') >= 0 || rawQuery.indexOf('\r') >= 0) {
            return null;
        }

        String canonical = String.join("\n", "GET", rawPath, rawQuery, tenant, workspace, subject, timestamp, nonce);
        String expected = hmacSha256Hex(proxySecret, "studio-obs-v1\n" + canonical);
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                signature.getBytes(StandardCharsets.US_ASCII))) {
            return null;
        }

        boolean turnSigned = hasHeader(request, TurnAccess.HEADER);
        if (turnSigned && !TurnAccess.matches(properties, request, canonical)) return null;

        synchronized (usedNonces) {
            if (usedNonces.size() >= MAX_NONCES) {
                usedNonces.entrySet().removeIf(e -> e.getValue() < now);
            }
            Long existing = usedNonces.get(nonce);
            if ((existing != null && existing >= now) || usedNonces.size() >= MAX_NONCES) {
                return null;
            }
            usedNonces.put(nonce, ts + 60);
        }

        return new RequestScope(tenant, workspace, subject, turnSigned ? Set.of("read", "read-turns") : Set.of("read"), true);
    }

    private static boolean checkScopePrecondition(HttpServletRequest request, RequestScope identity, boolean bearer) {
        List<String> expectedTenants = headerList(request, "X-Studio-Expected-Tenant");
        List<String> expectedWorkspaces = headerList(request, "X-Studio-Expected-Workspace");
        if (expectedTenants.isEmpty() && expectedWorkspaces.isEmpty()) {
            return true;
        }
        return bearer
                && expectedTenants.equals(List.of(identity.tenantId()))
                && expectedWorkspaces.equals(List.of(identity.workspaceId()));
    }

    private static String requiredPermission(String method, String path) {
        if ("/v1/alerts".equals(path) || path.startsWith("/v1/alerts/")) {
            return "admin";
        }
        if ("GET".equalsIgnoreCase(method)) {
            return "read";
        }
        if ("POST".equalsIgnoreCase(method) && INGEST_PATHS.contains(path)) {
            return "ingest";
        }
        return null;
    }

    private static String normalizePath(String uri) {
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        return uri.length() > 1 && uri.endsWith("/") ? uri.substring(0, uri.length() - 1) : uri;
    }

    private static boolean hasHeader(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        return values != null && values.hasMoreElements();
    }

    private static List<String> headerList(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        return values == null ? List.of() : Collections.list(values);
    }

    private static void writeError(HttpServletResponse response, int status, String detail, boolean bearerChallenge)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        if (bearerChallenge) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        response.getWriter().write("{\"detail\":\"" + detail + "\"}");
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static final class PayloadTooLargeException extends IOException {
        PayloadTooLargeException() {
            super("REQUEST_TOO_LARGE");
        }
    }

    private static final class BoundedRequestWrapper extends HttpServletRequestWrapper {
        private final long maxBytes;
        private ServletInputStream limitedStream;
        private BufferedReader limitedReader;

        BoundedRequestWrapper(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (limitedStream == null) {
                ServletInputStream delegate = super.getInputStream();
                limitedStream = new ServletInputStream() {
                    private long read;

                    private void account(long count) throws IOException {
                        if (count > 0 && (read += count) > maxBytes) {
                            throw new PayloadTooLargeException();
                        }
                    }

                    @Override
                    public int read() throws IOException {
                        int b = delegate.read();
                        if (b >= 0) account(1);
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = delegate.read(b, off, len);
                        account(n);
                        return n;
                    }

                    @Override
                    public boolean isFinished() {
                        return delegate.isFinished();
                    }

                    @Override
                    public boolean isReady() {
                        return delegate.isReady();
                    }

                    @Override
                    public void setReadListener(ReadListener readListener) {
                        delegate.setReadListener(readListener);
                    }
                };
            }
            return limitedStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (limitedReader == null) {
                String encoding = getCharacterEncoding();
                limitedReader = new BufferedReader(new InputStreamReader(
                        getInputStream(), encoding == null ? StandardCharsets.UTF_8.name() : encoding));
            }
            return limitedReader;
        }
    }

    public static String hmacSha256Hex(byte[] secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
