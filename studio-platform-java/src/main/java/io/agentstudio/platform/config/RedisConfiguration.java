package io.agentstudio.platform.config;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.platform.commons.cache.SnapshotCipher;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;

import redis.clients.jedis.ClientSetInfoConfig;
import redis.clients.jedis.Connection;
import redis.clients.jedis.ConnectionFactory;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.RedisClient;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.providers.PooledConnectionProvider;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.SSLParameters;

/** Private deployment configuration for the platform's optional Redis read cache. */
public final class RedisConfiguration {
    private static final Set<String> FIELDS =
            Set.of("host", "port", "username", "password", "tls", "prefix", "keyBase64", "allowPlaintextForTest");
    private static final int MAX_BYTES = 16 * 1024;

    private final String host;
    private final int port;
    private final String prefix;
    private final DefaultJedisClientConfig client;
    private final SnapshotCipher cipher;
    private final int poolMaxTotal;
    private final int poolMaxIdle;
    private final int poolMaxWaitMs;

    public static RedisConfiguration read(String file) {
        return read(file, System.getenv("STUDIO_ENV"), PlatformSettings.from(Map.of()));
    }

    public static RedisConfiguration from(String file, PlatformConfiguration config) {
        return read(file, config.settings().env(), config.settings());
    }

    static RedisConfiguration read(String file, String profile) {
        return read(file, profile, PlatformSettings.from(Map.of()));
    }

    static RedisConfiguration read(String file, String profile, PlatformSettings settings) {
        try {
            var path = Path.of(file);
            var attr = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
            if (!attr.isRegularFile()
                    || !attr.permissions().equals(PosixFilePermissions.fromString("rw-------"))
                    || !attr.owner().getName().equals(System.getProperty("user.name"))
                    || attr.size() > MAX_BYTES)
                throw new IllegalArgumentException();
            try (var stream = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
                try {
                    if (bytes.length > MAX_BYTES) throw new IllegalArgumentException();
                    var mapper = new ObjectMapper()
                            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
                    return new RedisConfiguration(mapper.readTree(bytes), profile, settings);
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            }
        } catch (RuntimeException | IOException invalid) {
            // Parser and filesystem exceptions may contain credentials or private paths.
            throw new IllegalArgumentException("Invalid STUDIO_PLATFORM_REDIS_FILE");
        }
    }

    private RedisConfiguration(JsonNode node, String profile, PlatformSettings platformSettings) {
        node.fieldNames().forEachRemaining(name -> {
            if (!FIELDS.contains(name)) throw new IllegalArgumentException();
        });
        host = required(node, "host");
        port = node.path("port").intValue();
        prefix = required(node, "prefix");
        boolean tls = node.path("tls").booleanValue();
        boolean directTest = "test".equals(profile) && node.path("allowPlaintextForTest").booleanValue()
                && node.path("username").isTextual() && !"default".equalsIgnoreCase(node.path("username").textValue());
        if (!node.path("tls").isBoolean()
                || (!tls && !directTest && !Set.of("127.0.0.1", "::1").contains(host))
                || !host.matches("[A-Za-z0-9.:-]{1,253}")
                || !node.path("port").isInt() || port < 1 || port > 65535
                || !prefix.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,47}"))
            throw new IllegalArgumentException();

        var settings = DefaultJedisClientConfig.builder()
                .password(required(node, "password"))
                .connectionTimeoutMillis(platformSettings.redisConnectTimeoutMs())
                .socketTimeoutMillis(platformSettings.redisSocketTimeoutMs())
                .clientSetInfoConfig(ClientSetInfoConfig.DISABLED);
        if (node.has("username")) settings.user(required(node, "username"));
        if (tls) {
            var ssl = new SSLParameters();
            ssl.setEndpointIdentificationAlgorithm("HTTPS");
            settings.ssl(true).sslParameters(ssl);
        }
        client = settings.build();
        poolMaxTotal = platformSettings.redisPoolMaxTotal();
        poolMaxIdle = platformSettings.redisPoolMaxIdle();
        poolMaxWaitMs = platformSettings.redisPoolMaxWaitMs();
        byte[] key = Base64.getDecoder().decode(required(node, "keyBase64"));
        try {
            cipher = new SnapshotCipher(key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static String required(JsonNode node, String field) {
        String value = node.path(field).textValue();
        if (value == null || value.isBlank()) throw new IllegalArgumentException();
        return value;
    }

    public String prefix() {
        return prefix;
    }

    public SnapshotCipher cipher() {
        return cipher;
    }

    private Socket connectDirect() {
        var socket = new Socket(Proxy.NO_PROXY);
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(host, port), client.getConnectionTimeoutMillis());
            socket.setSoTimeout(client.getSocketTimeoutMillis());
            return socket;
        } catch (IOException | RuntimeException error) {
            try { socket.close(); } catch (IOException close) { error.addSuppressed(close); }
            throw new JedisConnectionException("Redis connection failed", error);
        }
    }

    public RedisClient open() {
        var pool = new GenericObjectPoolConfig<Connection>();
        pool.setMaxTotal(poolMaxTotal);
        pool.setMaxIdle(poolMaxIdle);
        pool.setMaxWait(Duration.ofMillis(poolMaxWaitMs));
        pool.setJmxEnabled(false);
        var builder = RedisClient.builder().hostAndPort(host, port).clientConfig(client);
        if (!client.isSsl()) {
            var factory = new ConnectionFactory(this::connectDirect, client);
            return builder.connectionProvider(new PooledConnectionProvider(factory, pool)).build();
        }
        return builder.poolConfig(pool).build();
    }
}
