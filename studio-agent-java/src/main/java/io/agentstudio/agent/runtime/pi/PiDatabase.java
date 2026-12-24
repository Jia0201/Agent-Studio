package io.agentstudio.agent.runtime.pi;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.agent.runtime.pi.PiMappers.PiCutoverMapper;
import io.agentstudio.agent.runtime.pi.PiMappers.PiEntryMapper;
import io.agentstudio.agent.runtime.pi.PiMappers.PiEntryRow;
import io.agentstudio.agent.runtime.pi.PiMappers.PiSessionMapper;
import io.agentstudio.agent.runtime.pi.PiMappers.PiSessionRow;
import io.agentstudio.agent.runtime.pi.PiMappers.PiToolArgumentMapper;
import io.agentstudio.agent.runtime.pi.PiMappers.PiToolArgumentRow;
import io.agentstudio.agent.runtime.pi.PiMappers.PiToolCallMapper;
import io.agentstudio.agent.runtime.pi.PiMappers.PiToolCallRow;
import io.agentstudio.agent.runtime.pi.PiSessionTree.Entry;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** One Pi session belongs to exactly one tenant, runtime namespace and fixed Agent. */
public final class PiDatabase implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int WRITE_BATCH_SIZE = 128;
    private static final int READ_BATCH_SIZE = 500;

    private final DataSource pool;
    private final PiOrm orm;
    private final int node;
    private long last = -1;
    private int counter;

    record Owner(String session, String tenant, String namespace, String agent) {
        Owner {
            for (String value : List.of(session, tenant, namespace, agent)) {
                if (value.isBlank() || value.length() > 128 || !value.equals(value.strip()))
                    throw new IllegalArgumentException("Invalid Pi session scope");
            }
        }
    }

    record History(long key, String leaf, List<Entry> entries) {}

    PiDatabase(DataSource pool, int node) {
        this(pool, node, 15);
    }

    PiDatabase(DataSource pool, int node, int statementTimeoutSeconds) {
        this.pool = pool;
        this.node = node;
        this.orm = new PiOrm(pool, statementTimeoutSeconds);
    }

    static PiDatabase connect(Map<String, String> env) {
        String url = Objects.requireNonNull(env.get("STUDIO_PI_JDBC_URL"));
        if (!url.matches("jdbc:mysql://[A-Za-z0-9.-]+:[0-9]{1,5}/studio_pi_[a-z0-9_]{1,54}[?]sslMode=VERIFY_IDENTITY"))
            throw new IllegalArgumentException("Invalid Pi JDBC destination");
        int node = Integer.parseInt(env.get("STUDIO_PI_NODE_ID"));
        if (node < 1 || node > 1023) throw new IllegalArgumentException("Invalid Pi node ID");
        int maxPool = intSetting(env, "STUDIO_PI_DB_POOL_SIZE", 4, 1, 64);
        int minIdle = intSetting(env, "STUDIO_PI_DB_MIN_IDLE", 0, 0, maxPool);
        int connTimeout = intSetting(env, "STUDIO_PI_DB_CONNECTION_TIMEOUT_MS", 5000, 500, 120_000);
        int validationTimeout = intSetting(env, "STUDIO_PI_DB_VALIDATION_TIMEOUT_MS", 2000, 250, connTimeout - 1);
        int connectTimeout = intSetting(env, "STUDIO_PI_DB_CONNECT_TIMEOUT_MS", 5000, 250, 120_000);
        int socketTimeout = intSetting(env, "STUDIO_PI_DB_SOCKET_TIMEOUT_MS", 15000, 250, 300_000);
        int statementTimeout = intSetting(env, "STUDIO_PI_DB_STATEMENT_TIMEOUT_SECONDS", 15, 1, 300);

        var cfg = new HikariConfig();
        cfg.setPoolName(env.getOrDefault("STUDIO_PI_DB_POOL_NAME", "studio-pi"));
        cfg.setJdbcUrl(url);
        cfg.setUsername(Objects.requireNonNull(env.get("STUDIO_PI_JDBC_USER")));
        cfg.setPassword(Objects.requireNonNull(env.get("STUDIO_PI_JDBC_PASSWORD")));
        if (cfg.getUsername().isBlank() || "root".equalsIgnoreCase(cfg.getUsername()) || cfg.getPassword().isBlank())
            throw new IllegalArgumentException("Dedicated Pi credentials required");
        cfg.setMaximumPoolSize(maxPool);
        cfg.setMinimumIdle(minIdle);
        cfg.setConnectionTimeout(connTimeout);
        cfg.setValidationTimeout(validationTimeout);
        cfg.addDataSourceProperty("connectTimeout", Integer.toString(connectTimeout));
        cfg.addDataSourceProperty("socketTimeout", Integer.toString(socketTimeout));
        cfg.addDataSourceProperty("rewriteBatchedStatements", "true");
        cfg.addDataSourceProperty("autoReconnect", "false");
        return new PiDatabase(new HikariDataSource(cfg), node, statementTimeout);
    }

    private static int intSetting(Map<String, String> env, String key, int fallback, int min, int max) {
        String raw = env.get(key);
        if (raw == null || raw.isBlank()) return fallback;
        if (raw.matches("[0-9]{1,9}")) {
            int parsed = Integer.parseInt(raw);
            if (parsed >= min && parsed <= max) return parsed;
        }
        throw new IllegalArgumentException("Invalid " + key);
    }

    public static PiDatabase open(Map<String, String> env) {
        String backend = env.getOrDefault("STUDIO_PI_STORAGE_BACKEND", "files");
        String profile = env.getOrDefault("STUDIO_ENV", "development").strip().toLowerCase(java.util.Locale.ROOT);
        if ("files".equals(backend) && java.util.Set.of("development", "dev", "test", "local").contains(profile)
                && !env.containsKey("STUDIO_PI_MIGRATION_SHA256")
                && !env.containsKey("STUDIO_PI_JDBC_URL")) return null;
        if (!"mysql".equals(backend)) throw new IllegalArgumentException("Invalid Pi storage mode");
        if (!env.getOrDefault("STUDIO_PI_MIGRATION_SHA256", "").matches("[a-f0-9]{64}"))
            throw new IllegalStateException("Verified PI migration required");
        var store = connect(env);
        try {
            store.verify(env.get("STUDIO_PI_MIGRATION_SHA256"));
            return store;
        } catch (RuntimeException failure) {
            store.close();
            throw failure;
        }
    }

    void verify(String digest) {
        if (digest == null || !digest.matches("[a-f0-9]{64}"))
            throw new IllegalStateException("Pi migration digest required");
        transaction(c -> {
            var status = orm.mapper(PiCutoverMapper.class).readStatus();
            if (status == null || !digest.equals(status.sourceSha256)
                    || status.sessionCount > status.actualSessions
                    || status.entryCount > status.actualEntries)
                throw new IllegalStateException("Pi cutover required");
            return null;
        });
    }

    synchronized long id() {
        for (;;) {
            long millis = System.currentTimeMillis() - 1704067200000L;
            if (millis < last || millis < 0 || millis >= 1L << 41)
                throw new IllegalStateException("Invalid Pi clock");
            if (millis > last) { last = millis; counter = 0; }
            if (counter < 4096) return millis << 22 | (long) node << 12 | counter++;
            java.util.concurrent.locks.LockSupport.parkNanos(100000);
        }
    }

    interface Work<T> { T apply(Connection c) throws Exception; }

    <T> T transaction(Work<T> work) {
        return orm.transaction(work);
    }

    long create(Connection c, Owner owner) {
        long key = id();
        var row = new PiSessionRow();
        row.id = key;
        row.sessionId = owner.session();
        row.tenantId = owner.tenant();
        row.namespaceId = owner.namespace();
        row.agentId = owner.agent();
        if (orm.mapper(PiSessionMapper.class).insert(row) != 1)
            throw new IllegalStateException("Pi session write conflict");
        return key;
    }

    /** Batched 4-query load (session -> entries -> tool calls -> tool arguments) avoiding nested N+1 SQL. */
    History load(Connection c, Owner owner) throws Exception {
        var session = orm.mapper(PiSessionMapper.class).selectOne(
                new LambdaQueryWrapper<PiSessionRow>()
                        .eq(PiSessionRow::getSessionId, owner.session())
                        .eq(PiSessionRow::getTenantId, owner.tenant())
                        .eq(PiSessionRow::getNamespaceId, owner.namespace())
                        .eq(PiSessionRow::getAgentId, owner.agent()));
        if (session == null) throw new IllegalStateException("No matching Pi session");
        long key = session.id;
        List<PiEntryRow> entryRows = orm.mapper(PiEntryMapper.class).selectList(
                new LambdaQueryWrapper<PiEntryRow>()
                        .eq(PiEntryRow::getSessionKey, key)
                        .orderByAsc(PiEntryRow::getId));
        if (entryRows.isEmpty()) return new History(key, session.leafId, List.of());

        List<Long> entryKeys = entryRows.stream().map(r -> r.id).toList();
        List<PiToolCallRow> callRows = batchLoadCalls(entryKeys);
        Map<Long, List<PiToolCallRow>> callsByEntry = new LinkedHashMap<>();
        List<Long> callKeys = new ArrayList<>(callRows.size());
        for (var call : callRows) {
            callsByEntry.computeIfAbsent(call.entryKey, ignored -> new ArrayList<>()).add(call);
            callKeys.add(call.id);
        }

        Map<Long, List<PiToolArgumentRow>> argsByCall = new HashMap<>();
        for (var arg : batchLoadArguments(callKeys)) {
            argsByCall.computeIfAbsent(arg.callKey, ignored -> new ArrayList<>()).add(arg);
        }

        var entries = new ArrayList<Entry>(entryRows.size());
        for (var r : entryRows) {
            List<PiToolCallRow> entryCalls = callsByEntry.getOrDefault(r.id, List.of());
            List<ToolCall> calls = new ArrayList<>(entryCalls.size());
            for (var call : entryCalls) {
                calls.add(new ToolCall(
                        call.toolCallId,
                        call.toolName,
                        assembleArguments(call.id, argsByCall.getOrDefault(call.id, List.of()))));
            }
            entries.add(new Entry(
                    r.entryId,
                    r.parentEntryId,
                    r.messageRole,
                    r.content,
                    r.toolCallId,
                    r.toolName,
                    List.copyOf(calls),
                    r.eventTime));
        }
        return new History(key, session.leafId, entries);
    }

    private List<PiToolCallRow> batchLoadCalls(List<Long> entryKeys) {
        var mapper = orm.mapper(PiToolCallMapper.class);
        var result = new ArrayList<PiToolCallRow>();
        for (int i = 0; i < entryKeys.size(); i += READ_BATCH_SIZE) {
            result.addAll(mapper.findByEntryKeys(entryKeys.subList(i, Math.min(i + READ_BATCH_SIZE, entryKeys.size()))));
        }
        return result;
    }

    private List<PiToolArgumentRow> batchLoadArguments(List<Long> callKeys) {
        if (callKeys.isEmpty()) return List.of();
        var mapper = orm.mapper(PiToolArgumentMapper.class);
        var result = new ArrayList<PiToolArgumentRow>();
        for (int i = 0; i < callKeys.size(); i += READ_BATCH_SIZE) {
            result.addAll(mapper.findByCallKeys(callKeys.subList(i, Math.min(i + READ_BATCH_SIZE, callKeys.size()))));
        }
        return result;
    }

    void move(Connection c, long key, String previous, String target) {
        if (Objects.equals(previous, target)) return;
        if (orm.mapper(PiSessionMapper.class).compareAndSwapLeaf(key, previous, target) != 1)
            throw new IllegalStateException("Pi session write conflict");
    }

    static ObjectNode arguments(ToolCall call) throws Exception {
        ObjectNode args = JSON.readValue(call.argumentsJson(), ObjectNode.class);
        if (args == null) throw new IllegalArgumentException("Invalid tool arguments");
        return args;
    }

    void append(Connection c, long key, Entry item) throws Exception {
        long entryId = id();
        var entryRow = new PiEntryRow();
        entryRow.id = entryId;
        entryRow.sessionKey = key;
        entryRow.entryId = item.id();
        entryRow.parentEntryId = item.parentId();
        entryRow.messageRole = item.role();
        entryRow.content = item.content();
        entryRow.toolCallId = item.toolCallId();
        entryRow.toolName = item.toolName();
        entryRow.eventTime = item.timestamp();
        if (orm.mapper(PiEntryMapper.class).insert(entryRow) != 1)
            throw new IllegalStateException("Pi session write conflict");

        var callMapper = orm.mapper(PiToolCallMapper.class);
        var argRows = new ArrayList<PiToolArgumentRow>();
        int position = 0;
        for (var call : item.toolCalls()) {
            long callKey = id();
            var callRow = new PiToolCallRow();
            callRow.id = callKey;
            callRow.entryKey = entryId;
            callRow.positionNo = position++;
            callRow.toolCallId = call.id();
            callRow.toolName = call.name();
            if (callMapper.insert(callRow) != 1)
                throw new IllegalStateException("Pi session write conflict");
            collectArguments(argRows, callKey, callKey, arguments(call), 0, new int[]{0});
        }
        if (!argRows.isEmpty()) {
            var argMapper = orm.mapper(PiToolArgumentMapper.class);
            for (int i = 0; i < argRows.size(); i += WRITE_BATCH_SIZE) {
                var batch = argRows.subList(i, Math.min(i + WRITE_BATCH_SIZE, argRows.size()));
                if (argMapper.insertBatch(batch) != batch.size())
                    throw new IllegalStateException("Pi session write conflict");
            }
        }
        move(c, key, item.parentId(), item.id());
    }

    private void collectArguments(List<PiToolArgumentRow> out, long call, long parent,
            JsonNode arguments, int depth, int[] count) {
        if (depth > 48) throw new IllegalArgumentException("Argument depth exceeded");
        var keys = arguments.fieldNames();
        int position = 0;
        for (var value : arguments) {
            if (++count[0] > 16384) throw new IllegalArgumentException("Argument limit exceeded");
            long key = id();
            var row = new PiToolArgumentRow();
            row.id = key;
            row.callKey = call;
            row.parentKey = parent;
            row.positionNo = position++;
            row.fieldName = arguments.isObject() ? keys.next() : null;
            row.fieldType = value.getNodeType().name();
            row.fieldValue = value.isContainerNode() || value.isNull() ? null : value.asText();
            out.add(row);
            if (value.isContainerNode()) collectArguments(out, call, key, value, depth + 1, count);
        }
    }

    private String assembleArguments(long callId, List<PiToolArgumentRow> rows) throws Exception {
        var root = JSON.createObjectNode();
        Map<Long, JsonNode> parents = new HashMap<>();
        parents.put(callId, root);
        for (var row : rows) {
            JsonNode parent = parents.get(row.parentKey);
            if (parent == null || parent.size() != row.positionNo)
                throw new IllegalStateException("Malformed Pi argument");
            String text = row.fieldValue;
            JsonNode item = switch (row.fieldType) {
                case "OBJECT" -> JSON.createObjectNode();
                case "ARRAY" -> JSON.createArrayNode();
                case "STRING" -> JSON.getNodeFactory().textNode(text);
                case "NULL" -> JSON.nullNode();
                case "BOOLEAN", "NUMBER" -> JSON.readTree(text);
                default -> throw new IllegalStateException("Invalid Pi scalar");
            };
            if (parent instanceof ObjectNode object) object.set(row.fieldName, item);
            else ((ArrayNode) parent).add(item);
            if (item.isContainerNode()) parents.put(row.id, item);
        }
        return JSON.writeValueAsString(root);
    }

    @Override
    public void close() {
        if (pool instanceof HikariDataSource managed) managed.close();
    }
}
