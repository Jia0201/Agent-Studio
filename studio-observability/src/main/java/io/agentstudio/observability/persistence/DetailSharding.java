package io.agentstudio.observability.persistence;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Immutable obs-v1 100-shard table router for obs_detail_00..obs_detail_99.
 * Neither API input nor configuration can ever become a SQL table name.
 */
public final class DetailSharding {
    public static final String LOGICAL_DETAIL_TABLE = "obs_detail";
    public static final List<String> DETAIL_TABLES = IntStream.range(0, 100)
            .mapToObj(i -> String.format(Locale.ROOT, "obs_detail_%02d", i))
            .toList();
    public static final Set<String> DETAIL_TABLE_SET = Set.copyOf(DETAIL_TABLES);
    public static final List<String> METRIC_TRACE_KEYS = List.of("trace_id", "trace.id", "studio.trace.id");

    private static final Pattern METRIC_TRACE_PATTERN = Pattern.compile("^[A-Za-z0-9_.:@-]{1,128}$");
    private static final ThreadLocal<String> CURRENT_SHARD = new ThreadLocal<>();

    private DetailSharding() {}

    public static String tableFor(String tenantId, String workspaceId, String traceId, String fallback) {
        String effectiveTrace = traceId == null ? "" : traceId;
        String effectiveFallback = fallback == null ? "" : fallback;
        if (tenantId == null || tenantId.isEmpty()
                || workspaceId == null || workspaceId.isEmpty()
                || (effectiveTrace.isEmpty() && effectiveFallback.isEmpty())) {
            throw new IllegalArgumentException("Missing observation routing key");
        }
        String kind = effectiveTrace.isEmpty() ? "unlinked" : "trace";
        String keyValue = effectiveTrace.isEmpty() ? effectiveFallback : effectiveTrace;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("obs-v1".getBytes(StandardCharsets.UTF_8));
            for (String text : List.of(tenantId, workspaceId, kind, keyValue)) {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            byte[] hash = digest.digest();
            long unsigned = ByteBuffer.wrap(hash, 0, 8).getLong();
            int shardIndex = (int) Long.remainderUnsigned(unsigned, DETAIL_TABLES.size());
            return DETAIL_TABLES.get(shardIndex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String tableForTrace(String tenantId, String workspaceId, String traceId) {
        return tableFor(tenantId, workspaceId, traceId, "");
    }

    public static String currentShardTable() {
        String table = CURRENT_SHARD.get();
        if (table == null || !DETAIL_TABLE_SET.contains(table)) {
            throw new IllegalStateException("Observation shard table not bound");
        }
        return table;
    }

    public static <T> T withShard(String shardTable, java.util.function.Supplier<T> action) {
        if (!DETAIL_TABLE_SET.contains(shardTable)) {
            throw new IllegalArgumentException("Invalid observation shard table");
        }
        String previous = CURRENT_SHARD.get();
        CURRENT_SHARD.set(shardTable);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT_SHARD.remove();
            } else {
                CURRENT_SHARD.set(previous);
            }
        }
    }

    public static void runWithShard(String shardTable, Runnable action) {
        withShard(shardTable, () -> {
            action.run();
            return null;
        });
    }

    public static String extractMetricTrace(Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return null;
        }
        String found = null;
        for (String key : METRIC_TRACE_KEYS) {
            if (!attributes.containsKey(key)) {
                continue;
            }
            Object value = attributes.get(key);
            if (!(value instanceof String str) || !METRIC_TRACE_PATTERN.matcher(str).matches()) {
                throw new IllegalArgumentException("Ambiguous metric trace");
            }
            if (found != null && !found.equals(str)) {
                throw new IllegalArgumentException("Ambiguous metric trace");
            }
            found = str;
        }
        return found;
    }

    public static String validateObservationId(String value) {
        if (value == null || value.isEmpty() || !value.trim().equals(value)
                || value.length() > 128 || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid observation identifier");
        }
        return value;
    }

    public static List<String> allShardTables() {
        return Collections.unmodifiableList(DETAIL_TABLES);
    }
}
