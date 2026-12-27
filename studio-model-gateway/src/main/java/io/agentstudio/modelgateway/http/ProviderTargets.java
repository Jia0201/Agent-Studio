package io.agentstudio.modelgateway.http;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Set;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;

/** Provider routing uses server-approved bases, never a caller supplied IP or proxy. */
public final class ProviderTargets {
    private final List<HttpUrl> approved;
    private final boolean localFixtures;
    private final Set<String> origins;

    public ProviderTargets(Set<String> endpoints, Set<String> origins) {
        this(endpoints, origins, false);
    }

    ProviderTargets(Set<String> endpoints, Set<String> origins, boolean localFixtures) {
        this.approved = endpoints.stream().map(HttpUrl::get).toList();
        this.origins = Set.copyOf(origins);
        this.localFixtures = localFixtures;
    }

    HttpUrl validate(String raw, String method) {
        URI uri = URI.create(raw);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                || raw.indexOf('\\') >= 0 || !Set.of("http", "https").contains(uri.getScheme()))
            throw new IllegalArgumentException();
        var url = HttpUrl.get(raw);
        if ((localFixtures || !url.isHttps()) && !Set.of("localhost", "127.0.0.1", "::1").contains(url.host()))
            throw new IllegalArgumentException();
        if (!controlled(url)) {
            if (!url.isHttps()) throw new IllegalArgumentException();
            // An IP literal can be connected without invoking the HTTP client's DNS callback.
            if (url.host().contains(":") || url.host().matches("[0-9.]+")) {
                try {
                    if (!publicAddress(InetAddress.getByName(url.host()))) throw new IllegalArgumentException();
                } catch (UnknownHostException invalid) {
                    throw new IllegalArgumentException();
                }
            }
        }
        // A private-network exception cannot grant access to a different production origin.
        // Only an unauthenticated GET to a public HTTPS media CDN may cross origins.
        if (!allowedOrigin(url) && (!method.equals("GET") || controlled(url)))
            throw new IllegalArgumentException();
        return url;
    }

    boolean allowedOrigin(HttpUrl url) {
        return origins.isEmpty()
                || origins.contains(url.resolve("/").toString().replaceFirst("/$", ""));
    }

    private boolean controlled(HttpUrl url) {
        if (localFixtures) return true;
        for (var base : approved) {
            if (!url.scheme().equals(base.scheme()) || !url.host().equals(base.host())
                    || url.port() != base.port()) continue;
            String path = base.encodedPath().replaceFirst("/$", "");
            if (url.encodedPath().equals(path) || url.encodedPath().startsWith(path + "/")) return true;
        }
        return false;
    }

    void pin(OkHttpClient.Builder client, HttpUrl target) {
        boolean trusted = controlled(target);
        client.dns(host -> {
            if (!target.host().equals(host)) throw new UnknownHostException("Model host mismatch");
            var addresses = List.of(InetAddress.getAllByName(host));
            if (addresses.isEmpty() || addresses.stream().anyMatch(address ->
                    localFixtures || !target.isHttps() ? !address.isLoopbackAddress() : !trusted && !publicAddress(address)))
                throw new UnknownHostException("Model address denied");
            return addresses;
        });
    }

    static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] b = address.getAddress();
        if (b.length == 4) {
            int first = b[0] & 255, second = b[1] & 255;
            return first != 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127)
                    && !(first == 198 && (second == 18 || second == 19));
        }
        return b.length == 16 && (b[0] & 0xe0) == 0x20;
    }
}
