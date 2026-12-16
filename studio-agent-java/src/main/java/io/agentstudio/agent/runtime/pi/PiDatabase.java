package io.agentstudio.agent.runtime.pi;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import io.agentstudio.agent.runtime.pi.PiSessionTree.Entry;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** One Pi session belongs to exactly one tenant, runtime namespace and fixed Agent. */
public final class PiDatabase implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final DataSource pool;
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
        this.pool = pool;
        this.node = node;
    }

    static PiDatabase connect(Map<String, String> env) {
        String url = Objects.requireNonNull(env.get("STUDIO_PI_JDBC_URL"));
        if (!url.matches("jdbc:mysql://[A-Za-z0-9.-]+:[0-9]{1,5}/studio_pi_[a-z0-9_]{1,54}[?]sslMode=VERIFY_IDENTITY"))
            throw new IllegalArgumentException("Invalid Pi JDBC destination");
        int node = Integer.parseInt(env.get("STUDIO_PI_NODE_ID"));
        if (node < 1 || node > 1023) throw new IllegalArgumentException("Invalid Pi node ID");
        var cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(Objects.requireNonNull(env.get("STUDIO_PI_JDBC_USER")));
        cfg.setPassword(Objects.requireNonNull(env.get("STUDIO_PI_JDBC_PASSWORD")));
        if (cfg.getUsername().isBlank() || "root".equalsIgnoreCase(cfg.getUsername()) || cfg.getPassword().isBlank())
            throw new IllegalArgumentException("Dedicated Pi credentials required");
        cfg.setMaximumPoolSize(4);
        cfg.setMinimumIdle(0);
        cfg.setConnectionTimeout(5000);
        cfg.addDataSourceProperty("connectTimeout", "5000");
        cfg.addDataSourceProperty("socketTimeout", "15000");
        return new PiDatabase(new HikariDataSource(cfg), node);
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
            try (var stmt = c.createStatement();
                    var rows = stmt.executeQuery("SELECT source_sha256,session_count,entry_count,"
                            + "(SELECT COUNT(*) FROM pi_session),(SELECT COUNT(*) FROM pi_entry) "
                            + "FROM pi_cutover WHERE schema_version=1")) {
                if (!rows.next() || !digest.equals(rows.getString(1))
                        || rows.getLong(2) > rows.getLong(4) || rows.getLong(3) > rows.getLong(5))
                    throw new IllegalStateException("Pi cutover required");
            }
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
        try (var c = pool.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            try {
                T result = work.apply(c);
                c.commit();
                return result;
            } catch (Exception failure) {
                c.rollback();
                throw failure;
            }
        } catch (Exception failure) {
            throw new IllegalStateException("Pi session storage operation unconfirmed");
        }
    }

    private static void update(Connection c, String sql, Object... params) throws Exception {
        try (var q = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) q.setObject(i + 1, params[i]);
            if (q.executeUpdate() != 1) throw new IllegalStateException("Pi session write conflict");
        }
    }

    long create(Connection c, Owner owner) throws Exception {
        long key = id();
        update(c, "INSERT INTO pi_session(id,session_id,tenant_id,namespace_id,agent_id) VALUES(?,?,?,?,?)",
                key, owner.session(), owner.tenant(), owner.namespace(), owner.agent());
        return key;
    }

    History load(Connection c, Owner owner) throws Exception {
        try (var q = c.prepareStatement("SELECT id,leaf_id FROM pi_session WHERE session_id=? AND tenant_id=? AND namespace_id=? AND agent_id=?")) {
            q.setString(1, owner.session());
            q.setString(2, owner.tenant());
            q.setString(3, owner.namespace());
            q.setString(4, owner.agent());
            try (var row = q.executeQuery()) {
                if (!row.next()) throw new IllegalStateException("No matching Pi session");
                long key = row.getLong(1);
                var entries = new ArrayList<Entry>();
                try (var select = c.prepareStatement("SELECT * FROM pi_entry WHERE session_key=? ORDER BY id")) {
                    select.setLong(1, key);
                    try (var r = select.executeQuery()) {
                        while (r.next()) {
                            entries.add(new Entry(r.getString("entry_id"), r.getString("parent_entry_id"),
                                    r.getString("message_role"), r.getString("content"), r.getString("tool_call_id"),
                                    r.getString("tool_name"), tools(c, r.getLong("id")), r.getString("event_time")));
                        }
                    }
                }
                return new History(key, row.getString(2), entries);
            }
        }
    }

    void move(Connection c, long key, String previous, String target) throws Exception {
        if (Objects.equals(previous, target)) return;
        update(c, "UPDATE pi_session SET leaf_id=? WHERE id=? AND (leaf_id=? OR (leaf_id IS NULL AND ? IS NULL))",
                target, key, previous, previous);
    }

    static ObjectNode arguments(ToolCall call) throws Exception {
        ObjectNode args = JSON.readValue(call.argumentsJson(), ObjectNode.class);
        if (args == null) throw new IllegalArgumentException("Invalid tool arguments");
        return args;
    }

    void append(Connection c, long key, Entry item) throws Exception {
        long entry = id();
        update(c, "INSERT INTO pi_entry (id,session_key,entry_id,parent_entry_id,message_role,content,"
                + "tool_call_id,tool_name,event_time) VALUES(?,?,?,?,?,?,?,?,?)",
                entry, key, item.id(), item.parentId(), item.role(), item.content(),
                item.toolCallId(), item.toolName(), item.timestamp());
        int position = 0;
        for (var call : item.toolCalls()) {
            long callKey = id();
            update(c, "INSERT INTO pi_tool_call(id,entry_key,position_no,tool_call_id,tool_name) VALUES(?,?,?,?,?)",
                    callKey, entry, position++, call.id(), call.name());
            writeArguments(c, callKey, callKey, arguments(call), 0, new int[]{0});
        }
        move(c, key, item.parentId(), item.id());
    }

    private void writeArguments(Connection c, long call, long parent, JsonNode arguments, int depth, int[] count)
            throws Exception {
        if (depth > 48) throw new IllegalArgumentException("Argument depth exceeded");
        var keys = arguments.fieldNames();
        int position = 0;
        for (var value : arguments) {
            if (++count[0] > 16384) throw new IllegalArgumentException("Argument limit exceeded");
            long key = id();
            update(c, "INSERT INTO pi_tool_argument(id,call_key,parent_key,position_no,field_name,field_type,"
                    + "field_value) VALUES(?,?,?,?,?,?,?)", key, call, parent, position++,
                    arguments.isObject() ? keys.next() : null, value.getNodeType().name(),
                    value.isContainerNode() || value.isNull() ? null : value.asText());
            if (value.isContainerNode()) writeArguments(c, call, key, value, depth + 1, count);
        }
    }

    private List<ToolCall> tools(Connection c, long entry) throws Exception {
        var calls = new ArrayList<ToolCall>();
        try (var q = c.prepareStatement("SELECT id,tool_call_id,tool_name FROM pi_tool_call WHERE entry_key=? ORDER BY position_no")) {
            q.setLong(1, entry);
            try (var r = q.executeQuery()) {
                while (r.next()) calls.add(new ToolCall(r.getString(2), r.getString(3), readArguments(c, r.getLong(1))));
            }
        }
        return List.copyOf(calls);
    }

    private String readArguments(Connection c, long call) throws Exception {
        var root = JSON.createObjectNode();
        Map<Long, JsonNode> parents = new HashMap<>();
        parents.put(call, root);
        try (var q = c.prepareStatement("SELECT id,parent_key,position_no,field_name,field_type,field_value "
                + "FROM pi_tool_argument WHERE call_key=? ORDER BY id")) {
            q.setLong(1, call);
            try (var r = q.executeQuery()) {
                while (r.next()) {
                    JsonNode parent = parents.get(r.getLong(2));
                    if (parent == null || parent.size() != r.getInt(3))
                        throw new IllegalStateException("Malformed Pi argument");
                    String text = r.getString(6);
                    JsonNode item = switch (r.getString(5)) {
                        case "OBJECT" -> JSON.createObjectNode();
                        case "ARRAY" -> JSON.createArrayNode();
                        case "STRING" -> JSON.getNodeFactory().textNode(text);
                        case "NULL" -> JSON.nullNode();
                        case "BOOLEAN", "NUMBER" -> JSON.readTree(text);
                        default -> throw new IllegalStateException("Invalid Pi scalar");
                    };
                    if (parent instanceof ObjectNode object) object.set(r.getString(4), item);
                    else ((ArrayNode) parent).add(item);
                    if (item.isContainerNode()) parents.put(r.getLong(1), item);
                }
            }
        }
        return JSON.writeValueAsString(root);
    }

    @Override public void close() {
        if (pool instanceof HikariDataSource managed) managed.close();
    }
}
