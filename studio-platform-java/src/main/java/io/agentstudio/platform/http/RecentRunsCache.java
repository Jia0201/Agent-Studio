package io.agentstudio.platform.http;

import static java.nio.charset.StandardCharsets.US_ASCII;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.cache.SnapshotCipher;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.RedisConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import redis.clients.jedis.RedisClient;
import redis.clients.jedis.params.SetParams;

import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Read-only overview projection. The caller must authorize every request before lookup. */
final class RecentRunsCache implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RecentRunsCache.class);
    private static final int MAX_BYTES = 256 * 1024;
    private static final String TTL = "recentRunsCacheTtlMs";
    private static final String OBSERVED = "recentRunsObservedAt";
    private final RedisClient redis;
    private final SnapshotCipher cipher;
    private final String prefix;
    private final AtomicBoolean unavailable = new AtomicBoolean();

    RecentRunsCache(String path) {
        this(path == null ? null : RedisConfiguration.read(path));
    }

    RecentRunsCache(PlatformConfiguration platformConfig) {
        this(redisConfig(platformConfig));
    }

    private static RedisConfiguration redisConfig(PlatformConfiguration platformConfig) {
        String path = platformConfig == null ? null : platformConfig.value("STUDIO_PLATFORM_REDIS_FILE");
        return path == null ? null : RedisConfiguration.from(path, platformConfig);
    }

    private RecentRunsCache(RedisConfiguration config) {
        prefix = config == null ? null : config.prefix() + ":platform:recent:v1:";
        cipher = config == null ? null : config.cipher();
        redis = config == null ? null : config.open();
    }

    byte[] key(WorkspacePrincipal actor) throws Exception {
        // IDs are validated by WorkspacePrincipal and cannot contain a colon.
        var scope = actor.tenantId() + ":" + actor.workspaceId() + ":" + actor.userId();
        return (prefix + ConfigurationStore.hash(scope)).getBytes(US_ASCII);
    }

    private static int lifetime(ObjectNode snapshot) {
        return snapshot.has("recentRunsError") ? 2000 : 5000;
    }

    ObjectNode read(WorkspacePrincipal actor, Supplier<ObjectNode> source) {
        byte[] key = null;
        if (redis != null) {
            try {
                key = key(actor);
                byte[] sealed = redis.getrange(key, 0, MAX_BYTES + 28);
                if (sealed.length > 0) {
                    var hit = decode(key, sealed);
                    if (hit != null) {
                        available();
                        return hit;
                    }
                    redis.del(key);
                }
            } catch (Exception failure) {
                unavailable();
                key = null;
            }
        }
        // A miss or cache failure may read the source once. Never retry a failed source.
        var fresh = source.get().put(OBSERVED, Instant.now().toString());
        if (key != null) {
            int ttl = lifetime(fresh);
            try {
                byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(fresh.put(TTL, ttl));
                try {
                    if (bytes.length <= MAX_BYTES) {
                        String saved = redis.set(key, cipher.seal(key, bytes), SetParams.setParams().nx().px(ttl));
                        available();
                        if ("OK".equals(saved)) return fresh;
                    }
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            } catch (Exception failure) {
                unavailable();
            }
        }
        return fresh.put(TTL, 0);
    }

    private ObjectNode decode(byte[] key, byte[] sealed) {
        if (sealed.length > MAX_BYTES + 28) return null;
        try {
            byte[] bytes = cipher.open(key, sealed);
            try {
                var result = (ObjectNode) ConfigurationStore.JSON.readTree(bytes);
                var observed = Instant.parse(result.path(OBSERVED).asText());
                var now = Instant.now();
                // The signed observation time also bounds lifetime after a restore or TTL change.
                if (observed.isAfter(now) || !observed.plusMillis(lifetime(result)).isAfter(now)
                        || !result.path("recentRuns").isArray()
                        || result.path(TTL).asInt() != lifetime(result)) return null;
                return result;
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        } catch (Exception invalid) {
            return null;
        }
    }

    private void unavailable() {
        if (unavailable.compareAndSet(false, true))
            LOG.warn("Recent run cache unavailable, reading official events directly");
    }

    private void available() {
        if (unavailable.compareAndSet(true, false)) LOG.info("Recent run cache recovered");
    }

    @Override
    public void close() {
        if (redis != null) redis.close();
    }
}
