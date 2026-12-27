package io.agentstudio.knowledge.elastic;

import org.apache.http.Header;
import org.apache.http.HttpHost;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.DnsResolver;
import org.apache.http.impl.nio.conn.ManagedNHttpClientConnectionFactory;
import org.apache.http.impl.nio.conn.PoolingNHttpClientConnectionManager;
import org.apache.http.impl.nio.reactor.DefaultConnectingIOReactor;
import org.apache.http.impl.nio.reactor.IOReactorConfig;
import org.apache.http.message.BasicHeader;
import org.apache.http.nio.conn.NoopIOSessionStrategy;
import org.apache.http.nio.conn.SchemeIOSessionStrategy;
import org.elasticsearch.client.RestClient;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** A single deployment-selected Elasticsearch node. No discovery or failover to other nodes. */
public final class ElasticClientFactory {
    static final String KEY = "STUDIO_KNOWLEDGE_ES_";
    static final int CONCURRENCY = 8;

    private ElasticClientFactory() {}

    /** In the application Spring owns the client and closes it after the workers have stopped. */
    public static KnowledgeElastic index(Map<String, String> config, Optional<RestClient> client) {
        if (client.isPresent() != (value(config, "URL") != null)) throw invalid("URL");
        return new ElasticIndex(config, client.orElse(null));
    }

    public static RestClient create(Map<String, String> config) {
        boolean production = production(config);
        String url = origin(value(config, "URL"), production);
        String authorization = credentials(config);
        int connect = number(config, "CONNECT_TIMEOUT_MS", 100, 60_000);
        int request = number(config, "TIMEOUT_MS", 100, 300_000);
        var tls = ElasticTls.strategy(config, production, url.startsWith("https://"));
        var strategies = RegistryBuilder.<SchemeIOSessionStrategy>create()
                .register("http", NoopIOSessionStrategy.INSTANCE)
                .register("https", tls)
                .build();
        var reactorConfig = IOReactorConfig.custom().setIoThreadCount(2)
                .setConnectTimeout(connect).setSoTimeout(request).build();
        PoolingNHttpClientConnectionManager pool;
        try {
            var reactor = new DefaultConnectingIOReactor(reactorConfig);
            pool = new PoolingNHttpClientConnectionManager(reactor,
                    ManagedNHttpClientConnectionFactory.INSTANCE, strategies,
                    (DnsResolver) ElasticClientFactory::lookup);
        } catch (IOException failure) {
            throw new IllegalStateException("Knowledge Elasticsearch connection manager unavailable");
        }
        pool.setMaxTotal(CONCURRENCY);
        pool.setDefaultMaxPerRoute(CONCURRENCY);
        try {
            return RestClient.builder(HttpHost.create(url))
                    .setDefaultHeaders(new Header[] {
                        new BasicHeader("Authorization", authorization),
                        new BasicHeader("Accept", "application/json")
                    })
                    .setCompressionEnabled(false)
                    .setRequestConfigCallback(builder -> builder.setRedirectsEnabled(false)
                            .setAuthenticationEnabled(false)
                            .setConnectionRequestTimeout(connect).setConnectTimeout(connect)
                            .setSocketTimeout(request))
                    .setHttpClientConfigCallback(builder -> builder.setConnectionManager(pool)
                            .disableCookieManagement().disableAuthCaching())
                    .build();
        } catch (RuntimeException failure) {
            try {
                pool.shutdown();
            } catch (IOException shutdown) {
                throw new IllegalStateException("Knowledge Elasticsearch connection manager shutdown failed");
            }
            throw invalid("URL");
        }
    }

    static IllegalArgumentException invalid(String name) {
        return new IllegalArgumentException("Invalid " + KEY + name);
    }

    /** Read the bootstrapped service settings verbatim, without substituting secret placeholders. */
    static String value(Map<String, String> config, String name) {
        String value = config.get(KEY + name);
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean production(Map<String, String> config) {
        // Only the two explicit non-production profiles may send credentials over loopback HTTP.
        return switch (config.getOrDefault("STUDIO_ENV", "production")) {
            case "production" -> true;
            case "development", "test" -> false;
            default -> throw new IllegalArgumentException("Invalid STUDIO_ENV");
        };
    }

    static int number(Map<String, String> config, String name, int min, int max) {
        try {
            int value = Integer.parseInt(value(config, name));
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) {
            // Configuration values must never appear in an exception.
        }
        throw invalid(name);
    }

    private static String origin(String url, boolean production) {
        if (url == null || url.length() > 512) throw invalid("URL");
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !uri.getRawPath().isEmpty() && !uri.getRawPath().equals("/")
                    || uri.getRawAuthority().endsWith(":") || uri.getPort() == 0
                    || uri.getPort() > 65535) throw invalid("URL");
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            boolean local = !production && host.equals("127.0.0.1");
            if (!"https".equals(uri.getScheme()) && !(local && "http".equals(uri.getScheme())))
                throw invalid("URL");
            if (host.endsWith(".") || host.contains("%") || host.equals("localhost")
                    || host.equals("metadata") || host.startsWith("metadata.")
                    || host.equals("127.0.0.1") && !local) throw invalid("URL");
            // Validate literals up front as well as at connection time.
            if (host.startsWith("[") || host.matches("[0-9.]+")) {
                var address = lookup(host)[0];
                if (!host.startsWith("[") && !host.equals(address.getHostAddress())) throw invalid("URL");
            }
            return uri.getScheme() + "://" + uri.getRawAuthority();
        } catch (IllegalArgumentException | UnknownHostException ignored) {
            throw invalid("URL");
        }
    }

    /** Pin requests to the configured TLS peer and check every DNS result on each new connection. */
    private static InetAddress[] lookup(String host) throws UnknownHostException {
        var addresses = InetAddress.getAllByName(host);
        for (var address : addresses) {
            if (address.isAnyLocalAddress() || address.isMulticastAddress() || address.isLinkLocalAddress()
                    || address instanceof Inet6Address ipv6 && ipv6.isIPv4CompatibleAddress()
                    || address.isLoopbackAddress() && !"127.0.0.1".equals(host)
                    || "100.100.100.200".equals(address.getHostAddress())
                    || "fd00:ec2:0:0:0:0:0:254".equals(address.getHostAddress()))
                throw new UnknownHostException("Unapproved knowledge search address");
        }
        return addresses;
    }

    private static String credentials(Map<String, String> config) {
        String key = value(config, "API_KEY");
        String user = value(config, "USER");
        String password = value(config, "PASSWORD");
        if (key != null) {
            if (user != null || password != null || !key.matches("[a-zA-Z0-9_+./-]{1,4096}={0,2}"))
                throw invalid("API_KEY");
            return "ApiKey " + key;
        }
        if (user == null || user.contains(":") || user.length() > 512 || password == null
                || password.length() > 4096 || user.chars().anyMatch(Character::isISOControl)
                || password.chars().anyMatch(Character::isISOControl)) throw invalid("USER/PASSWORD");
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
}
