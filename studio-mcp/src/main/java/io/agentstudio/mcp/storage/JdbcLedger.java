package io.agentstudio.mcp.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.agentstudio.mcp.protocol.McpFailure;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Dedicated MCP database. A successful claim is committed before a tool is invoked. */
public final class JdbcLedger implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DataSource pool;
    private final int node;
    private long last = -1;
    private int sequence;

    JdbcLedger(DataSource pool, int node) {
        if (node < 1 || node > 1023) throw new IllegalArgumentException("Invalid STUDIO_MCP_NODE_ID");
        this.pool = pool;
        this.node = node;
    }

    static JdbcLedger connect(Map<String, String> env) {
        String url = Objects.requireNonNull(env.get("STUDIO_MCP_JDBC_URL"));
        if (!url.matches("jdbc:mysql://[A-Za-z0-9.-]+:[0-9]{1,5}/studio_mcp_[a-z0-9_]{1,53}[?]sslMode=VERIFY_IDENTITY"))
            throw new IllegalArgumentException("Invalid dedicated MCP JDBC URL");
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(Objects.requireNonNull(env.get("STUDIO_MCP_JDBC_USER")));
        config.setPassword(Objects.requireNonNull(env.get("STUDIO_MCP_JDBC_PASSWORD")));
        if (config.getUsername().isBlank() || config.getUsername().equalsIgnoreCase("root")
                || config.getPassword().isBlank()) throw new IllegalArgumentException("Dedicated MCP account required");
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(5000);
        config.addDataSourceProperty("connectTimeout", "5000");
        config.addDataSourceProperty("socketTimeout", "15000");
        config.addDataSourceProperty("rewriteBatchedStatements", "true");
        int node = Integer.parseInt(env.get("STUDIO_MCP_NODE_ID"));
        if (node < 1 || node > 1023) throw new IllegalArgumentException("Invalid STUDIO_MCP_NODE_ID");
        return new JdbcLedger(new HikariDataSource(config), node);
    }

    public static JdbcLedger open(Map<String, String> env) {
        String backend = env.getOrDefault("STUDIO_MCP_STORAGE_BACKEND", "files");
        String profile = env.getOrDefault("STUDIO_ENV", "development").strip().toLowerCase(java.util.Locale.ROOT);
        if ("files".equals(backend) && java.util.Set.of("development", "dev", "test", "local").contains(profile)
                && !env.containsKey("STUDIO_MCP_MIGRATION_SHA256")
                && !env.containsKey("STUDIO_MCP_JDBC_URL")) return null;
        if (!"mysql".equals(backend)) throw new IllegalArgumentException("Invalid MCP storage mode");
        if (!env.getOrDefault("STUDIO_MCP_MIGRATION_SHA256", "").matches("[a-f0-9]{64}"))
            throw new IllegalStateException("Verified MCP migration required");
        JdbcLedger ledger = connect(env);
        try {
            ledger.verify(env.get("STUDIO_MCP_MIGRATION_SHA256"));
            return ledger;
        } catch (RuntimeException failure) {
            ledger.close();
            throw failure;
        }
    }

    void verify(String digest) {
        if (digest == null || !digest.matches("[0-9a-f]{64}")) throw new McpFailure("MCP_CUTOVER_REQUIRED");
        transaction(c -> {
            try (var stmt = c.createStatement();
                    var rows = stmt.executeQuery("SELECT source_sha256,binding_count,receipt_count,"
                            + "(SELECT COUNT(*) FROM mcp_binding),(SELECT COUNT(*) FROM mcp_receipt) "
                            + "FROM mcp_cutover WHERE schema_version=1")) {
                if (!rows.next() || !digest.equals(rows.getString(1))
                        || rows.getLong(2) > rows.getLong(4) || rows.getLong(3) > rows.getLong(5))
                    throw new McpFailure("MCP_CUTOVER_REQUIRED");
            }
            return null;
        });
    }

    synchronized long nextId() {
        long now;
        do {
            now = System.currentTimeMillis() - 1704067200000L;
            if (now < last || now < 0 || now >= (1L << 41)) throw new McpFailure("INVALID_CLOCK");
            if (now > last) { last = now; sequence = 0; }
            if (sequence < 4096) return (now << 22) | ((long) node << 12) | sequence++;
            java.util.concurrent.locks.LockSupport.parkNanos(100000);
        } while (true);
    }

    interface Work<T> { T apply(Connection connection) throws Exception; }

    <T> T transaction(Work<T> work) {
        try (Connection c = pool.getConnection()) {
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
        } catch (McpFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    private static String text(JsonNode node, String key) {
        return node.path(key).asText(null);
    }

    public boolean claim(String journal, String key, ObjectNode record) {
        return transaction(c -> insert(c, true, journal, key, record));
    }

    public boolean bind(String kind, String key, Object binding) {
        return transaction(c -> insert(c, false, kind, key, JSON.valueToTree(binding)));
    }

    boolean insert(Connection c, boolean receipt, String kind, String key, ObjectNode data) throws SQLException {
        long id = nextId();
        var scope = data.path("scope");
        String actor = scope.path("actorId").asText(text(scope, "applicationId"));
        String sql = receipt
                ? "INSERT INTO mcp_receipt (id,journal_key,operation_key,tenant_id,workspace_id,subject_id,"
                    + "fingerprint,operation_state,started_at,completed_at,operation_id,tool_name) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)"
                : "INSERT INTO mcp_binding (id,binding_kind,binding_key,tenant_id,workspace_id,subject_id,"
                    + "resource_id,revision,endpoint,catalog_hash) VALUES (?,?,?,?,?,?,?,?,?,?)";
        var fields = data.deepCopy();
        try (var stmt = c.prepareStatement(sql)) {
            stmt.setLong(1, id);
            stmt.setString(2, kind);
            stmt.setString(3, key);
            stmt.setString(4, text(scope, "tenantId"));
            stmt.setString(5, text(scope, "workspaceId"));
            stmt.setString(6, actor);
            if (receipt) {
                stmt.setString(7, text(data, "fingerprint"));
                stmt.setString(8, text(data, "state"));
                stmt.setString(9, text(data, "startedAt"));
                stmt.setString(10, text(data, "completedAt"));
                stmt.setString(11, text(data, "operationId"));
                stmt.setString(12, text(data, "tool"));
                fields.remove(List.of("fingerprint","state","startedAt","completedAt","operationId","tool"));
            } else {
                stmt.setString(7, data.path("connectionId").asText(text(scope, "resourceId")));
                stmt.setString(8, data.path("revision").asText(text(scope, "revision")));
                stmt.setString(9, text(data, "endpoint"));
                stmt.setString(10, text(data.path("catalog"), "hash"));
                fields.remove("endpoint");
            }
            try {
                stmt.executeUpdate();
            } catch (SQLException duplicate) {
                if (duplicate.getErrorCode() != 1062 && !"23505".equals(duplicate.getSQLState())) throw duplicate;
                return false;
            }
        }
        LedgerFields.write(c, receipt ? "operation" : "binding", id, fields, this::nextId);
        return true;
    }

    public ObjectNode read(boolean receipt, String kind, String key) {
        return transaction(c -> read(c, receipt, kind, key));
    }

    ObjectNode read(Connection c, boolean receipt, String kind, String key) throws SQLException {
        String sql = receipt
                ? "SELECT * FROM mcp_receipt WHERE journal_key=? AND operation_key=?"
                : "SELECT * FROM mcp_binding WHERE binding_kind=? AND binding_key=?";
        try (var stmt = c.prepareStatement(sql)) {
            stmt.setString(1, kind);
            stmt.setString(2, key);
            try (var row = stmt.executeQuery()) {
                if (!row.next()) return null;
                ObjectNode data = LedgerFields.read(c, receipt ? "operation" : "binding", row.getLong("id"));
                if (receipt) {
                    data.put("fingerprint", row.getString("fingerprint"));
                    data.put("state", row.getString("operation_state"));
                    for (String[] pair : new String[][] {{"started_at","startedAt"},{"completed_at","completedAt"},
                            {"operation_id","operationId"},{"tool_name","tool"}})
                        if (row.getString(pair[0]) != null) data.put(pair[1], row.getString(pair[0]));
                    if ("completed".equals(data.path("state").asText()) && !data.hasNonNull("result"))
                        throw new McpFailure("JOURNAL_UNAVAILABLE");
                } else data.put("endpoint", row.getString("endpoint"));
                return data;
            }
        }
    }

    public void finish(String journal, String key, String fingerprint, Object result, String completed) {
        transaction(c -> {
            try (var stmt = c.prepareStatement("SELECT id FROM mcp_receipt WHERE journal_key=? "
                    + "AND operation_key=? AND fingerprint=? AND operation_state='unknown' FOR UPDATE")) {
                stmt.setString(1, journal);
                stmt.setString(2, key);
                stmt.setString(3, fingerprint);
                try (var row = stmt.executeQuery()) {
                    if (!row.next()) throw new McpFailure("TOOL_RESULT_UNKNOWN");
                    long id = row.getLong(1);
                    ObjectNode fields = LedgerFields.read(c, "operation", id);
                    fields.set("result", JSON.valueToTree(result));
                    try (var delete = c.prepareStatement("DELETE FROM mcp_value WHERE owner_kind='operation' AND owner_id=?")) {
                        delete.setLong(1, id);
                        delete.executeUpdate();
                    }
                    LedgerFields.write(c, "operation", id, fields, this::nextId);
                    try (var done = c.prepareStatement("UPDATE mcp_receipt SET operation_state='completed',completed_at=? WHERE id=?")) {
                        done.setString(1, completed);
                        done.setLong(2, id);
                        done.executeUpdate();
                    }
                }
            }
            return null;
        });
    }

    public List<String> page(String journal, long offset, int limit) {
        return transaction(c -> {
            try (var stmt = c.prepareStatement("SELECT operation_key FROM mcp_receipt WHERE journal_key=? ORDER BY id LIMIT ? OFFSET ?")) {
                stmt.setString(1, journal);
                stmt.setInt(2, limit);
                stmt.setLong(3, offset);
                try (var rows = stmt.executeQuery()) {
                    var keys = new ArrayList<String>();
                    while (rows.next()) keys.add(rows.getString(1));
                    return keys;
                }
            }
        });
    }

    @Override public void close() {
        if (pool instanceof HikariDataSource managed) managed.close();
    }
}
