package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.number;
import static io.agentstudio.platform.persistence.Jdbc.text;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static java.nio.charset.StandardCharsets.US_ASCII;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.cache.SnapshotCipher;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.config.RedisConfiguration;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.RelationalValues;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Response;
import redis.clients.jedis.exceptions.JedisAccessControlException;
import redis.clients.jedis.params.SetParams;

/** Only presentation data from a verified, immutable MCP version. Never authorizes a request. */
public final class McpDirectoryCache implements AutoCloseable {
    // All mutable pointers are checked by MySQL on every request. A new version has a new key.
    private static final int TTL_SECONDS = 86400;
    private static final int MAX_BYTES = 8192;
    private final AtomicLong nextWarning = new AtomicLong();
    private final String prefix;
    private final SnapshotCipher cipher;
    private final Store store;

    @FunctionalInterface
    interface Summary {
        ObjectNode verify(Map<String, Object> row, String body) throws Exception;
    }

    interface Store {
        List<byte[]> read(List<byte[]> keys);
        void write(Map<byte[], byte[]> entries);
        void close();
    }

    McpDirectoryCache(String prefix, SnapshotCipher cipher, Store store) {
        this.prefix = prefix + ":platform:mcp-summary:1:";
        this.cipher = cipher;
        this.store = store;
    }

    public static McpDirectoryCache open(PlatformConfiguration config) {
        String file = config.value("STUDIO_PLATFORM_REDIS_FILE");
        if (file == null) return null;
        return open(RedisConfiguration.from(file, config));
    }

    public static McpDirectoryCache open(String file) {
        if (file == null) return null;
        return open(RedisConfiguration.read(file));
    }

    private static McpDirectoryCache open(RedisConfiguration config) {
        var redis = config.open();
        return new McpDirectoryCache(config.prefix(), config.cipher(), new Store() {
            public List<byte[]> read(List<byte[]> keys) {
                try (var pipeline = redis.pipelined()) {
                    var results = new ArrayList<Response<byte[]>>(keys.size());
                    for (var key : keys) results.add(pipeline.getrange(key, 0, MAX_BYTES));
                    pipeline.sync();
                    return results.stream().map(Response::get).toList();
                }
            }

            public void write(Map<byte[], byte[]> entries) {
                try (var pipeline = redis.pipelined()) {
                    var results = new ArrayList<Response<String>>(entries.size());
                    var expires = SetParams.setParams().ex(TTL_SECONDS);
                    entries.forEach((key, value) -> results.add(pipeline.set(key, value, expires)));
                    pipeline.sync();
                    results.forEach(Response::get);
                }
            }

            public void close() {
                redis.close();
            }
        });
    }

    private byte[] key(Map<String, Object> row) throws Exception {
        // The directory query has already checked the session, membership and current owner.
        var identity = List.of("tenant_id", "space_id", "user_id", "id", "revision",
                "version_id", "body_root", "content_hash", "created_at");
        var parts = new ArrayList<String>(identity.size());
        for (String name : identity) {
            String value = text(row, name);
            if (value.isBlank()) throw Jdbc.fail(409, "MCP_WORKSPACE_HASH_MISMATCH");
            parts.add(value);
        }
        return (prefix + ConfigurationStore.hash(JSON.writeValueAsString(parts))).getBytes(US_ASCII);
    }

    private ObjectNode decode(byte[] key, byte[] value) {
        if (value == null || value.length == 0 || value.length > MAX_BYTES) return null;
        try {
            var entry = JSON.readTree(cipher.open(key, value));
            long age = System.currentTimeMillis() - entry.path("at").asLong();
            if (age >= 0 && age < TTL_SECONDS * 1000L && entry.get("item") instanceof ObjectNode item)
                return item;
        } catch (Exception invalid) {
            // An unreadable or misplaced entry is a miss. Never log its contents.
        }
        return null;
    }

    List<ObjectNode> read(Jdbc db, List<Map<String, Object>> rows, Summary summary) throws Exception {
        if (rows.isEmpty()) return List.of();
        var keys = new ArrayList<byte[]>(rows.size());
        for (var row : rows) keys.add(key(row));
        List<byte[]> envelopes = null;
        try {
            envelopes = store.read(keys);
        } catch (RuntimeException error) {
            warn("read", error);
        }
        var items = new ArrayList<ObjectNode>(rows.size());
        var missing = new LinkedHashSet<Long>();
        for (int i = 0; i < rows.size(); i++) {
            var hit = envelopes == null ? null : decode(keys.get(i), envelopes.get(i));
            items.add(hit);
            if (hit == null) missing.add(number(rows.get(i), "body_root"));
        }
        if (missing.isEmpty()) return items;

        // Do not hold a connection while waiting for Redis. One batch covers all missed roots.
        var bodies = db.read(c -> RelationalValues.load(c, missing));
        var writes = new LinkedHashMap<byte[], byte[]>();
        for (int i = 0; i < rows.size(); i++) {
            if (items.get(i) != null) continue;
            var row = rows.get(i);
            var item = summary.verify(row, bodies.get(number(row, "body_root")));
            items.set(i, item);
            if (envelopes == null) continue;
            try {
                var entry = JSON.createObjectNode().put("at", System.currentTimeMillis());
                entry.set("item", item);
                byte[] key = keys.get(i);
                byte[] sealed = cipher.seal(key, JSON.writeValueAsBytes(entry));
                if (sealed.length <= MAX_BYTES) writes.put(key, sealed);
            } catch (Exception failure) {
                warn("encode", failure);
            }
        }
        if (!writes.isEmpty()) {
            try {
                store.write(writes);
            } catch (RuntimeException failure) {
                warn("write", failure);
            }
        }
        return items;
    }

    private void warn(String operation, Exception error) {
        long now = System.currentTimeMillis();
        long due = nextWarning.get();
        if (now >= due && nextWarning.compareAndSet(due, now + 60_000)) {
            String reason = error instanceof JedisAccessControlException ? "access_denied" : "unavailable";
            LoggerFactory.getLogger(McpDirectoryCache.class).warn(
                    "mcp_summary_cache_unavailable operation={} reason={}", operation, reason);
        }
    }

    @Override
    public void close() {
        store.close();
    }
}
