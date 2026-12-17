package io.agentstudio.platform.config;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/** Only deployment configuration can opt a service into a non-loopback origin. */
public final class ServiceOrigins {
    private final Map<String, String> environment;
    private final SessionMode mode;
    private final boolean managed;

    public ServiceOrigins(Map<String, String> environment) {
        this(environment, false);
    }

    private ServiceOrigins(Map<String, String> environment, boolean managed) {
        this.environment = Map.copyOf(environment);
        this.mode = SessionMode.configured(this.environment);
        this.managed = managed;
    }

    public URI gateway(URI base) {
        return checked(base, "STUDIO_TRUSTED_GATEWAY_ORIGIN");
    }

    public SessionMode sessionMode() { return mode; }

    public boolean scopedSessions() { return mode.scoped(); }

    public boolean isolatedSessions() { return mode == SessionMode.REQUIRED; }

    public URI dataplane(URI base) {
        return checked(base, "STUDIO_TRUSTED_DATAPLANE_ORIGIN");
    }

    /** The secondary client must not inherit the primary gateway's trust or scoped protocol. */
    public ServiceOrigins nativeAgentScope(URI primary, URI control, URI runtime) {
        if (mode != SessionMode.EXECUTION)
            throw new IllegalArgumentException("Managed routing requires execution mode");
        gateway(primary);
        checkNativeOrigin(control, "STUDIO_TRUSTED_NATIVE_GATEWAY_ORIGIN", primary);
        checkNativeOrigin(runtime, "STUDIO_TRUSTED_NATIVE_DATAPLANE_ORIGIN", primary);
        return new ServiceOrigins(Map.of(
                "STUDIO_SESSION_SANDBOX_MODE", "off",
                "STUDIO_TRUSTED_GATEWAY_ORIGIN", control.toString(),
                "STUDIO_TRUSTED_DATAPLANE_ORIGIN", runtime.toString()), true);
    }

    private void checkNativeOrigin(URI origin, String key, URI gateway) {
        validate(origin, key);
        String pin = environment.get(key);
        if (pin == null ? !loopback(origin)
                : !origin.resolve("/").equals(checked(URI.create(pin), key).resolve("/")))
            throw new IllegalArgumentException("Unapproved native service origin");
        if (!loopback(origin) && !"https".equals(origin.getScheme())
                || endpoint(gateway).equals(endpoint(origin)))
            throw new IllegalArgumentException("Dedicated secure native origin required");
    }

    private static boolean loopback(URI uri) {
        return Set.of("127.0.0.1", "localhost").contains(uri.getHost());
    }

    private static String endpoint(URI uri) {
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT).replaceFirst("[.]$", "");
        if (host.equals("127.0.0.1")) host = "localhost";
        int port = uri.getPort() != -1 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80;
        return uri.getScheme() + "://" + host + ":" + port;
    }

    public URI mcp(URI base) {
        return checked(base, "STUDIO_TRUSTED_MCP_ORIGIN");
    }

    public URI observability(URI base) {
        URI origin = checked(base, "STUDIO_TRUSTED_OBS_ORIGIN");
        if (!Set.of("127.0.0.1", "localhost").contains(origin.getHost())
                && !origin.getScheme().equals("https"))
            throw new IllegalArgumentException("Remote STUDIO_OBS_URL requires HTTPS");
        return origin;
    }

    /** The platform uses only the administrator-supplied script node, never a package URL. */
    public URI skillSandbox() {
        URI origin;
        try {
            origin = checked(URI.create(environment.getOrDefault("SKILL_SANDBOX_URL", "")),
                    "SKILL_SANDBOX_URL");
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid SKILL_SANDBOX_URL");
        }
        if (!Set.of("127.0.0.1", "localhost").contains(origin.getHost())
                && !"https".equals(origin.getScheme()))
            throw new IllegalArgumentException("Remote SKILL_SANDBOX_URL requires HTTPS");
        return origin;
    }

    private static void validate(URI base, String setting) {
        if (base.getHost() == null
                || base.getRawAuthority().endsWith(":")
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null
                || !Set.of("", "/").contains(base.getRawPath())
                || !Set.of("http", "https").contains(base.getScheme())
                || base.getPort() == 0
                || base.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid internal service origin for " + setting);
        }
    }

    private URI checked(URI base, String setting) {
        validate(base, setting);
        if (loopback(base)) return base;
        String pinned = environment.get(setting);
        if (pinned == null || !base.equals(URI.create(pinned))) {
            throw new IllegalArgumentException("Unapproved internal service origin for " + setting);
        }
        return base;
    }

    /** Compare the socket peer, never a client-supplied forwarding header. */
    public boolean acceptsModelCaller(InetAddress peer) {
        return accepts(peer, "STUDIO_TRUSTED_DATAPLANE_ORIGIN");
    }

    public boolean acceptsSkillCaller(InetAddress peer) {
        return !managed && accepts(peer, "STUDIO_TRUSTED_GATEWAY_ORIGIN");
    }

    private boolean accepts(InetAddress peer, String setting) {
        if (!managed && peer.isLoopbackAddress()) return true;
        String pinned = environment.get(setting);
        if (pinned == null) return false;
        URI origin = checked(URI.create(pinned), setting);
        if (setting.equals("STUDIO_TRUSTED_GATEWAY_ORIGIN") && !"https".equals(origin.getScheme()))
            return false;
        String host = origin.getHost();
        try {
            return Arrays.asList(InetAddress.getAllByName(host)).contains(peer);
        } catch (UnknownHostException unavailable) {
            return false;
        }
    }
}
