package io.agentstudio.agent.runtime.gateway;

import redis.clients.jedis.ClientSetInfoConfig;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLParameters;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static io.agentstudio.agent.runtime.gateway.GatewayPersistence.required;

/** Opaque notifications only. Redis cannot select the actor, move a cursor or authorize an action. */
final class RedisWakeups implements AutoCloseable {
    private final String channel;
    private final HostAndPort endpoint;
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
        var cfg = GatewayPersistence.config(file,
                Set.of("host", "port", "username", "password", "prefix", "tls", "keyBase64"));
        String host = required(cfg, "host");
        int port = cfg.path("port").intValue();
        String prefix = required(cfg, "prefix");
        boolean tls = cfg.path("tls").booleanValue();
        if (!prefix.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,47}") || !host.matches("[A-Za-z0-9.:-]{1,253}")
                || !cfg.path("port").isInt() || port < 1 || port > 65535 || !cfg.path("tls").isBoolean()
                || (!tls && !Set.of("127.0.0.1", "::1").contains(host)))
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
        endpoint = new HostAndPort(host, port);
        channel = prefix + ":runtime:wake";
        key = GatewayPersistence.key(cfg);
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

    void publish(String topic) { pending.offer(topic); }
    boolean ready() { return subscribed; }

    void start(Consumer<String> wake) {
        workers.execute(() -> {
            while (!workers.isShutdown()) {
                try (var client = new Jedis(endpoint, config)) {
                    subscriber = client;
                    if (workers.isShutdown()) return;
                    client.subscribe(new JedisPubSub() {
                        @Override public void onSubscribe(String name, int count) { subscribed = true; }
                        @Override public void onMessage(String name, String token) {
                            if (name.equals(channel) && token.length() == 64) wake.accept(token);
                        }
                    }, channel);
                } catch (RuntimeException lost) {
                    subscribed = false;
                    pause();
                } finally {
                    subscribed = false;
                    subscriber = null;
                }
            }
        });
        workers.execute(() -> {
            while (!workers.isShutdown()) {
                try (var client = new Jedis(endpoint, config)) {
                    while (!workers.isShutdown()) client.publish(channel, pending.take());
                } catch (InterruptedException closed) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException lost) {
                    pause();
                }
            }
        });
    }

    private void pause() {
        if (workers.isShutdown()) return;
        try { Thread.sleep(3000); }
        catch (InterruptedException closed) { Thread.currentThread().interrupt(); }
    }

    public void close() {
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
