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

    public ServiceOrigins(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
        this.mode = SessionMode.configured(this.environment);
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

    private URI checked(URI base, String setting) {
        if (base.getHost() == null
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null
                || !Set.of("", "/").contains(base.getRawPath())
                || !Set.of("http", "https").contains(base.getScheme())
                || base.getPort() == 0
                || base.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid internal service origin for " + setting);
        }
        if (Set.of("127.0.0.1", "localhost").contains(base.getHost())) return base;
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
        return accepts(peer, "STUDIO_TRUSTED_GATEWAY_ORIGIN");
    }

    private boolean accepts(InetAddress peer, String setting) {
        if (peer.isLoopbackAddress()) return true;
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
