package io.agentstudio.agent.runtime.gateway;

import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Connection;
import redis.clients.jedis.ConnectionFactory;
import redis.clients.jedis.RedisClient;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.providers.PooledConnectionProvider;
import redis.clients.jedis.ClientSetInfoConfig;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.DefaultJedisSocketFactory;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.JedisSocketFactory;
import redis.clients.jedis.exceptions.JedisConnectionException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static io.agentstudio.agent.runtime.gateway.GatewayPersistence.required;

/** Redis transports opaque notifications and sealed SDK state. MySQL authorizes every resume. */
final class RedisWakeups implements AutoCloseable, RuntimeJournal.ContextCache {
    private static final Logger LOG = LoggerFactory.getLogger(RedisWakeups.class);
    private final long initialBackoffMs;
    private final long maxBackoffMs;
    private final String statePrefix;
    private final RedisClient contexts;
    private volatile long retryAfter;
    private final ThreadPoolExecutor writes = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), job -> {
                var t = new Thread(job, "studio-runtime-context-cache");
                t.setDaemon(true);
                return t;
            });
    private final String channel;
    // Suppress our own Pub/Sub echo. The tag identifies one process, never a customer.
    private final String publisher = java.util.UUID.randomUUID() + ":";
    private final JedisSocketFactory sockets;
    private final DefaultJedisClientConfig config;
    private final byte[] key;
    private final ArrayBlockingQueue<String> pending = new ArrayBlockingQueue<>(256);
    private final ExecutorService workers = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "studio-runtime-notify");
        t.setDaemon(true);
        return t;
    });
    private volatile Jedis subscriber;
    private volatile boolean subscribed;

    RedisWakeups(String file) {
        this(file, System.getenv("STUDIO_ENV"), 1000L, 30_000L);
    }

    RedisWakeups(String file, String profile) {
        this(file, profile, 1000L, 30_000L);
    }

    RedisWakeups(String file, String profile, long initialBackoffMs, long maxBackoffMs) {
        this.initialBackoffMs = Math.max(100L, initialBackoffMs);
        this.maxBackoffMs = Math.max(this.initialBackoffMs, maxBackoffMs);
        var cfg = GatewayPersistence.config(file,
                Set.of("host", "port", "username", "password", "prefix", "tls", "keyBase64", "allowPlaintextForTest"));
        String host = required(cfg, "host");
        int port = cfg.path("port").intValue();
        String prefix = required(cfg, "prefix");
        boolean tls = cfg.path("tls").booleanValue();
        boolean directTest = "test".equals(profile) && cfg.path("allowPlaintextForTest").booleanValue()
                && cfg.path("username").isTextual() && !"default".equalsIgnoreCase(cfg.path("username").textValue());
        if (!prefix.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,47}") || !host.matches("[A-Za-z0-9.:-]{1,253}")
                || !cfg.path("port").isInt() || port < 1 || port > 65535 || !cfg.path("tls").isBoolean()
                || (!tls && !directTest && !Set.of("127.0.0.1", "::1").contains(host)))
            throw new IllegalArgumentException("Invalid Redis destination");
        var builder = DefaultJedisClientConfig.builder().password(required(cfg,"password"))
                .connectionTimeoutMillis(1200).socketTimeoutMillis(1200)
                .clientSetInfoConfig(ClientSetInfoConfig.DISABLED);
        if (cfg.has("username")) builder.user(required(cfg,"username"));
        if (tls) {
            var params = new SSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            builder.ssl(true).sslParameters(params);
        }
        config = builder.build();
        sockets = tls ? new DefaultJedisSocketFactory(new HostAndPort(host, port), config)
                : () -> connectDirect(host, port, config);
        channel = prefix + ":runtime:wake";
        key = GatewayPersistence.key(cfg);
        statePrefix = prefix + ":runtime:context:1:";
        var fast = builder.connectionTimeoutMillis(250).socketTimeoutMillis(250).build();
        var pool = new GenericObjectPoolConfig<Connection>();
        pool.setMaxTotal(8);
        pool.setMaxIdle(4);
        pool.setMaxWait(java.time.Duration.ofMillis(30));
        pool.setJmxEnabled(false);
        JedisSocketFactory dataSockets = tls ? new DefaultJedisSocketFactory(new HostAndPort(host, port), fast)
                : () -> connectDirect(host, port, fast);
        var provider = new PooledConnectionProvider(new ConnectionFactory(dataSockets, fast), pool);
        contexts = RedisClient.builder().hostAndPort(host, port).clientConfig(fast).connectionProvider(provider).build();
    }

    private byte[] contextKey(String session) {
        return (statePrefix + topic("context/" + session)).getBytes(StandardCharsets.US_ASCII);
    }

    private boolean coolingDown() {
        return retryAfter != 0 && System.nanoTime() - retryAfter < 0;
    }

    private void unavailable() {
        if (!coolingDown()) LOG.warn("RUNTIME_CONTEXT_CACHE_UNAVAILABLE");
        retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    }

    @Override public byte[] read(String session) {
        if (coolingDown()) return null;
        try {
            return contexts.getrange(contextKey(session), 0, (4 << 20) + 28);
        } catch (RuntimeException offline) {
            unavailable();
            return null;
        }
    }

    @Override public void stage(String session, byte[] ciphertext) {
        if (coolingDown()) return;
        byte[] target = contextKey(session);
        try {
            writes.execute(() -> {
                try {
                    contexts.set(target, ciphertext, SetParams.setParams().ex(1800));
                } catch (RuntimeException offline) {
                    unavailable();
                }
            });
        } catch (RejectedExecutionException busy) {
            // No unbounded backlog of session data. The next turn can read the durable copy.
        }
    }

    private static Socket connectDirect(String host, int port, DefaultJedisClientConfig config) {
        var socket = new Socket(Proxy.NO_PROXY);
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(host, port), config.getConnectionTimeoutMillis());
            socket.setSoTimeout(config.getSocketTimeoutMillis());
            return socket;
        } catch (IOException | RuntimeException error) {
            try { socket.close(); } catch (IOException close) { error.addSuppressed(close); }
            throw new JedisConnectionException("Redis connection failed", error);
        }
    }

    String topic(String session) {
        try {
            var hash = Mac.getInstance("HmacSHA256");
            hash.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(hash.doFinal(session.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException unsupported) {
            throw new IllegalStateException("Missing HMAC support");
        }
    }

    void publish(String topic) {
        if (!pending.offer(topic)) {
            // A saturated queue must not permanently lose a terminal notification.
            pending.clear();
            pending.offer("*");
        }
    }
    boolean ready() { return subscribed; }

    void start(Consumer<String> wake) {
        workers.execute(() -> {
            long delayMs = initialBackoffMs;
            while (!workers.isShutdown()) {
                try (var client = new Jedis(sockets, config)) {
                    subscriber = client;
                    if (workers.isShutdown()) return;
                    long[] resetDelay = {delayMs};
                    client.subscribe(new JedisPubSub() {
                        @Override public void onSubscribe(String name, int count) {
                            subscribed = true;
                            wake.accept(""); // Catch up active subscriptions once after a Redis reconnect.
                            resetDelay[0] = initialBackoffMs;
                        }
                        @Override public void onMessage(String name, String token) {
                            if (!name.equals(channel) || token.startsWith(publisher)) return;
                            if (token.length() == publisher.length() + 1 && token.endsWith(":*")) wake.accept("");
                            else if (token.length() == publisher.length() + 64) wake.accept(token.substring(publisher.length()));
                            else if (token.length() == 64) wake.accept(token);
                        }
                    }, channel);
                    delayMs = resetDelay[0];
                } catch (RuntimeException lost) {
                    subscribed = false;
                    if (!workers.isShutdown()) {
                        LOG.warn("runtime_redis_subscribe_retry type={} backoffMs={}",
                                lost.getClass().getSimpleName(), delayMs);
                        pause(delayMs);
                        delayMs = Math.min(maxBackoffMs, delayMs * 2);
                    }
                } finally {
                    subscribed = false;
                    subscriber = null;
                }
            }
        });
        workers.execute(() -> {
            long delayMs = initialBackoffMs;
            while (!workers.isShutdown()) {
                try (var client = new Jedis(sockets, config)) {
                    while (!workers.isShutdown()) {
                        String token = pending.take();
                        client.publish(channel, publisher + token);
                        delayMs = initialBackoffMs;
                    }
                } catch (InterruptedException closed) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException lost) {
                    if (!workers.isShutdown()) {
                        publish("*");
                        LOG.warn("runtime_redis_publish_retry type={} backoffMs={}",
                                lost.getClass().getSimpleName(), delayMs);
                        pause(delayMs);
                        delayMs = Math.min(maxBackoffMs, delayMs * 2);
                    }
                }
            }
        });
    }

    private void pause(long delayMs) {
        if (workers.isShutdown()) return;
        try { Thread.sleep(delayMs); }
        catch (InterruptedException closed) { Thread.currentThread().interrupt(); }
    }

    public void close() {
        writes.shutdownNow();
        contexts.close();
        workers.shutdownNow();
        var current = subscriber;
        if (current != null) {
            try { current.close(); }
            catch (RuntimeException ignored) { /* transport already closed */ }
        }
        pending.clear();
        Arrays.fill(key, (byte) 0);
    }
}
