package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/** Read-only description of this HTTP gateway. Never retain full endpoint URLs in the view. */
final class GatewayPolicy {
    static final String SCOPED_PREFIX = "/internal/isolated";
    static final String HEALTH = "/healthz";
    static final String CATALOGUE = "/api/v1/runtimes";
    static final int HTTP_BACKLOG = 128;
    static final int SCOPED_JSON_MAX_BYTES = 8 << 20;
    private static final int MAX_ORIGINS = 100;
    private static final int MAX_ORIGIN_LENGTH = 300;

    private final int endpointCount;
    private final List<String> origins;

    GatewayPolicy(Set<String> allowedEndpoints) {
        if (allowedEndpoints == null) allowedEndpoints = Set.of();
        endpointCount = allowedEndpoints.size();
        var safe = new TreeSet<String>();
        for (String endpoint : allowedEndpoints) {
            String origin = origin(endpoint);
            if (origin == null) continue;
            safe.add(origin);
            if (safe.size() > MAX_ORIGINS) safe.pollLast();
        }
        origins = List.copyOf(safe);
    }

    private static String origin(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        int port = uri.getPort();
        if (!("https".equals(scheme) || "http".equals(scheme)) || host == null || host.contains("%")
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || port == 0 || port > 65535) return null;
        String origin = scheme + "://" + host.toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port);
        return origin.length() <= MAX_ORIGIN_LENGTH ? origin : null;
    }

    ObjectNode snapshot(InetSocketAddress listener, int httpMaxThreads, RuntimeRegistry registry) {
        var address = listener.getAddress();
        var result = JsonNodeFactory.instance.objectNode();
        result.put("port", listener.getPort());
        result.put("bindScope", address.isLoopbackAddress() ? "loopback" :
                address.isAnyLocalAddress() ? "any" : "specific");
        result.put("sessionIsolation", registry.sessionMode());
        result.put("controlAuth", "bearer");
        result.put("dataAuth", "internalTokenAndNamespace");
        result.put("rejectBrowserHeaders", true);
        var paths = result.putArray("publicGetPaths").add(HEALTH).add(CATALOGUE);
        if (registry.scopedSessions()) paths.add(SCOPED_PREFIX + CATALOGUE);
        result.set("enabledRuntimes", registry.enabledRuntimeIds());
        result.put("ipAllowlist", false);
        result.put("modelEndpointAllowlistCount", endpointCount);
        var endpoints = result.putArray("modelEndpointOrigins");
        origins.forEach(endpoints::add);
        // Connection backlog and worker capacity are not requests-per-time-window limits.
        result.put("requestRateLimit", false);
        result.put("httpMaxThreads", httpMaxThreads);
        result.put("httpBacklog", HTTP_BACKLOG);
        if (registry.scopedSessions()) result.put("scopedJsonMaxBytes", SCOPED_JSON_MAX_BYTES);
        else result.putNull("scopedJsonMaxBytes");
        return result;
    }
}
