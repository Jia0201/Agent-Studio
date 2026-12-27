package io.agentstudio.platform.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashSet;
import java.util.Set;

/** Non-secret settings for the platform's authenticated knowledge connection. */
public final class KnowledgeConnection {
    private static final String PREFIX = "STUDIO_KNOWLEDGE_";
    private final Set<InetAddress> peers;
    public final String origin;
    public final int connectTimeoutMs;
    public final int timeoutMs;

    public KnowledgeConnection(PlatformConfiguration config) {
        int port = positive(config, "PORT", 65535);
        connectTimeoutMs = positive(config, "CONNECT_TIMEOUT_MS", 60_000);
        timeoutMs = positive(config, "PROXY_TIMEOUT_MS", 600_000);
        String url = config.configured(PREFIX + "URL")
                .replace("${STUDIO_KNOWLEDGE_PORT}", Integer.toString(port));
        try {
            if (url.contains("$") || url.length() > 512) throw new IllegalArgumentException();
            // The same origin policy as evaluation: an exact loopback port or a TLS peer.
            origin = EvaluationOrigin.validate(url.endsWith("/") ? url.substring(0, url.length() - 1) : url, port);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid " + PREFIX + "URL");
        }
        peers = privatePeers(config.value(PREFIX + "TRUSTED_CALLBACK_ADDRESSES"));
    }

    public boolean trusted(InetAddress address) {
        return address != null && (address.isLoopbackAddress() || peers.contains(address));
    }

    private static int positive(PlatformConfiguration config, String key, int max) {
        try {
            int value = Integer.parseInt(config.configured(PREFIX + key));
            if (value > 0 && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // Never echo configuration values.
        }
        throw new IllegalArgumentException("Invalid " + PREFIX + key);
    }

    private static Set<InetAddress> privatePeers(String list) {
        if (list == null) return Set.of();
        var peers = new HashSet<InetAddress>();
        try {
            for (var value : list.split(",", -1)) {
                String raw = value.strip();
                if (!raw.matches("[0-9]{1,3}(?:[.][0-9]{1,3}){3}")
                        && !(raw.contains(":") && raw.matches("[0-9a-fA-F:]+")))
                    throw new IllegalArgumentException();
                InetAddress address = InetAddress.getByName(raw);
                boolean uniqueLocal = address.getAddress().length == 16
                        && (address.getAddress()[0] & 0xfe) == 0xfc;
                if (!address.isLoopbackAddress() && !address.isSiteLocalAddress() && !uniqueLocal)
                    throw new IllegalArgumentException();
                peers.add(address);
            }
        } catch (IllegalArgumentException | UnknownHostException invalid) {
            throw new IllegalArgumentException("Invalid " + PREFIX + "TRUSTED_CALLBACK_ADDRESSES");
        }
        return Set.copyOf(peers);
    }
}
