package io.agentstudio.mcp.storage;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.storage.McpEntities.McpBindingRow;
import io.agentstudio.mcp.storage.McpEntities.McpReceiptRow;
import io.agentstudio.mcp.storage.McpMappers.McpBindingMapper;
import io.agentstudio.mcp.storage.McpMappers.McpCutoverMapper;
import io.agentstudio.mcp.storage.McpMappers.McpReceiptMapper;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;

/**
 * Dedicated MCP MySQL ledger backed by HikariCP + MyBatis-Plus 3.5.12 + mybatis-spring.
 * A successful claim is committed before any upstream tool is invoked.
 */
public final class JdbcLedger implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(JdbcLedger.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int DEFAULT_POOL_SIZE = 4;
    private static final int DEFAULT_MIN_IDLE = 0;
    private static final int DEFAULT_CONNECTION_TIMEOUT_MS = 5_000;
    private static final int DEFAULT_VALIDATION_TIMEOUT_MS = 5_000;
    private static final int DEFAULT_IDLE_TIMEOUT_MS = 300_000;
    private static final int DEFAULT_MAX_LIFETIME_MS = 1_800_000;
    private static final int DEFAULT_INIT_FAIL_TIMEOUT_MS = 10_000;
    private static final int DEFAULT_SOCKET_TIMEOUT_MS = 15_000;
    private static final int DEFAULT_STATEMENT_TIMEOUT_SECONDS = 15;
    private static final int DEFAULT_MAX_PAGE_SIZE = 500;
    private static final int DEFAULT_INSERT_BATCH = 256;

    public record PoolOptions(
            int poolSize,
            int minIdle,
            int connectionTimeoutMs,
            int validationTimeoutMs,
            int idleTimeoutMs,
            int maxLifetimeMs,
            int initializationFailTimeoutMs,
            int socketTimeoutMs,
            int statementTimeoutSeconds,
            int maxPageSize,
            int insertBatch) {
        public static PoolOptions defaults() {
            return new PoolOptions(
                    DEFAULT_POOL_SIZE,
                    DEFAULT_MIN_IDLE,
                    DEFAULT_CONNECTION_TIMEOUT_MS,
                    DEFAULT_VALIDATION_TIMEOUT_MS,
                    DEFAULT_IDLE_TIMEOUT_MS,
                    DEFAULT_MAX_LIFETIME_MS,
                    DEFAULT_INIT_FAIL_TIMEOUT_MS,
                    DEFAULT_SOCKET_TIMEOUT_MS,
                    DEFAULT_STATEMENT_TIMEOUT_SECONDS,
                    DEFAULT_MAX_PAGE_SIZE,
                    DEFAULT_INSERT_BATCH);
        }
    }

    private final DataSource pool;
    private final McpOrm orm;
    private final int node;
    private long last = -1;
    private int sequence;

    JdbcLedger(DataSource pool, int node) {
        this(pool, node, DEFAULT_STATEMENT_TIMEOUT_SECONDS, DEFAULT_MAX_PAGE_SIZE, DEFAULT_INSERT_BATCH);
    }

    JdbcLedger(
            DataSource pool,
            int node,
            int statementTimeoutSeconds,
            int maxPageSize,
            int insertBatch) {
        if (node < 1 || node > 1023) throw new IllegalArgumentException("Invalid STUDIO_MCP_NODE_ID");
        this.pool = pool;
        this.orm = new McpOrm(pool, statementTimeoutSeconds, maxPageSize, insertBatch);
        this.node = node;
    }

    static JdbcLedger connect(Map<String, String> env) {
        return connect(env, PoolOptions.defaults());
    }

    static JdbcLedger connect(Map<String, String> env, PoolOptions options) {
        String url = Objects.requireNonNull(env.get("STUDIO_MCP_JDBC_URL"));
        if (!url.matches("jdbc:mysql://[A-Za-z0-9.-]+:[0-9]{1,5}/studio_mcp_[a-z0-9_]{1,53}[?]sslMode=VERIFY_IDENTITY"))
            throw new IllegalArgumentException("Invalid dedicated MCP JDBC URL");
        var config = new HikariConfig();
        config.setPoolName("studio-mcp-pool");
        config.setJdbcUrl(url);
        config.setUsername(Objects.requireNonNull(env.get("STUDIO_MCP_JDBC_USER")));
        config.setPassword(Objects.requireNonNull(env.get("STUDIO_MCP_JDBC_PASSWORD")));
        if (config.getUsername().isBlank() || config.getUsername().equalsIgnoreCase("root")
                || config.getPassword().isBlank()) throw new IllegalArgumentException("Dedicated MCP account required");
        config.setMaximumPoolSize(options.poolSize());
        config.setMinimumIdle(options.minIdle());
        config.setConnectionTimeout(options.connectionTimeoutMs());
        config.setValidationTimeout(options.validationTimeoutMs());
        config.setIdleTimeout(options.idleTimeoutMs());
        config.setMaxLifetime(options.maxLifetimeMs());
        config.setInitializationFailTimeout(options.initializationFailTimeoutMs());
        config.setAutoCommit(true);
        config.addDataSourceProperty("connectTimeout", String.valueOf(options.connectionTimeoutMs()));
        config.addDataSourceProperty("socketTimeout", String.valueOf(options.socketTimeoutMs()));
        config.addDataSourceProperty("rewriteBatchedStatements", "true");
        config.addDataSourceProperty("useLocalSessionState", "true");
        config.addDataSourceProperty("elideSetAutoCommits", "true");
        config.addDataSourceProperty("cachePrepStmts", "true");
        config.addDataSourceProperty("prepStmtCacheSize", "250");
        config.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        int node = Integer.parseInt(env.get("STUDIO_MCP_NODE_ID"));
        if (node < 1 || node > 1023) throw new IllegalArgumentException("Invalid STUDIO_MCP_NODE_ID");
        return new JdbcLedger(
                new HikariDataSource(config),
                node,
                options.statementTimeoutSeconds(),
                options.maxPageSize(),
                options.insertBatch());
    }

    public static JdbcLedger open(Map<String, String> env) {
        return open(env, PoolOptions.defaults());
    }

    public static JdbcLedger open(Map<String, String> env, PoolOptions options) {
        String backend = env.getOrDefault("STUDIO_MCP_STORAGE_BACKEND", "files");
        String profile = env.getOrDefault("STUDIO_ENV", "development").strip().toLowerCase(Locale.ROOT);
        if ("files".equals(backend) && Set.of("development", "dev", "test", "local").contains(profile)
                && !env.containsKey("STUDIO_MCP_MIGRATION_SHA256")
                && !env.containsKey("STUDIO_MCP_JDBC_URL")) {
            if (!"test".equals(profile)) {
                LOG.warn("MCP gateway using local JSON file fallback (profile={}); "
                        + "configure STUDIO_MCP_STORAGE_BACKEND=mysql for MySQL ledger persistence.", profile);
            }
            return null;
        }
        if (!"mysql".equals(backend)) throw new IllegalArgumentException("Invalid MCP storage mode");
        if (!env.getOrDefault("STUDIO_MCP_MIGRATION_SHA256", "").matches("[a-f0-9]{64}"))
            throw new IllegalStateException("Verified MCP migration required");
        JdbcLedger ledger = connect(env, options);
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
        readOnly(session -> {
            Map<String, Object> row = session.getMapper(McpCutoverMapper.class).cutoverSummary();
            if (row == null) throw new McpFailure("MCP_CUTOVER_REQUIRED");
            String sourceSha = stringColumn(row, "source_sha256");
            long expectedBindings = longColumn(row, "binding_count");
            long expectedReceipts = longColumn(row, "receipt_count");
            long actualBindings = longColumn(row, "actual_bindings");
            long actualReceipts = longColumn(row, "actual_receipts");
            if (!digest.equals(sourceSha)
                    || expectedBindings > actualBindings
                    || expectedReceipts > actualReceipts) {
                throw new McpFailure("MCP_CUTOVER_REQUIRED");
            }
            return null;
        });
    }

    synchronized long nextId() {
        long now = System.currentTimeMillis() - 1704067200000L;
        if (now < last || now < 0 || now >= (1L << 41)) throw new McpFailure("INVALID_CLOCK");
        if (now == last && sequence >= 4096) {
            for (int retry = 0; now == last && retry < 100; retry++) {
                LockSupport.parkNanos(100_000L);
                now = System.currentTimeMillis() - 1704067200000L;
            }
            if (now <= last || now >= (1L << 41)) throw new McpFailure("INVALID_CLOCK");
        }
        if (now > last) {
            last = now;
            sequence = 0;
        }
        return (now << 22) | ((long) node << 12) | sequence++;
    }

    interface SessionWork<T> { T apply(SqlSession session) throws Exception; }

    <T> T readOnly(SessionWork<T> work) {
        try {
            return orm.readOnly(session -> {
                try {
                    return work.apply(session);
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new McpFailure("JOURNAL_UNAVAILABLE");
                }
            });
        } catch (McpFailure failure) {
            throw failure;
        } catch (Exception failure) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    <T> T transaction(SessionWork<T> work) {
        try {
            return orm.transaction(session -> {
                try {
                    return work.apply(session);
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new McpFailure("JOURNAL_UNAVAILABLE");
                }
            });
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
        return transaction(session -> insert(session, true, journal, key, record));
    }

    public boolean bind(String kind, String key, Object binding) {
        return transaction(session -> insert(session, false, kind, key, JSON.valueToTree(binding)));
    }

    boolean insert(SqlSession session, boolean receipt, String kind, String key, ObjectNode data) {
        long id = nextId();
        var scope = data.path("scope");
        String actor = scope.path("actorId").asText(text(scope, "applicationId"));
        var fields = data.deepCopy();
        try {
            if (receipt) {
                McpReceiptRow row = new McpReceiptRow();
                row.setId(id);
                row.setJournalKey(kind);
                row.setOperationKey(key);
                row.setTenantId(text(scope, "tenantId"));
                row.setWorkspaceId(text(scope, "workspaceId"));
                row.setSubjectId(actor);
                row.setFingerprint(text(data, "fingerprint"));
                row.setOperationState(text(data, "state"));
                row.setStartedAt(text(data, "startedAt"));
                row.setCompletedAt(text(data, "completedAt"));
                row.setOperationId(text(data, "operationId"));
                row.setToolName(text(data, "tool"));
                session.getMapper(McpReceiptMapper.class).insert(row);
                fields.remove(List.of("fingerprint", "state", "startedAt", "completedAt", "operationId", "tool"));
            } else {
                McpBindingRow row = new McpBindingRow();
                row.setId(id);
                row.setBindingKind(kind);
                row.setBindingKey(key);
                row.setTenantId(text(scope, "tenantId"));
                row.setWorkspaceId(text(scope, "workspaceId"));
                row.setSubjectId(actor);
                row.setResourceId(data.path("connectionId").asText(text(scope, "resourceId")));
                row.setRevision(data.path("revision").asText(text(scope, "revision")));
                row.setEndpoint(text(data, "endpoint"));
                row.setCatalogHash(text(data.path("catalog"), "hash"));
                session.getMapper(McpBindingMapper.class).insert(row);
                fields.remove("endpoint");
            }
        } catch (RuntimeException duplicate) {
            if (isDuplicateKey(duplicate)) {
                return false;
            }
            throw duplicate;
        }
        LedgerFields.write(session, receipt ? "operation" : "binding", id, fields, this::nextId, orm.insertBatch());
        return true;
    }

    public ObjectNode read(boolean receipt, String kind, String key) {
        return readOnly(session -> read(session, receipt, kind, key));
    }

    ObjectNode read(SqlSession session, boolean receipt, String kind, String key) {
        if (receipt) {
            McpReceiptRow row = session.getMapper(McpReceiptMapper.class).selectOne(
                    new LambdaQueryWrapper<McpReceiptRow>()
                            .select(McpReceiptRow::getId, McpReceiptRow::getFingerprint,
                                    McpReceiptRow::getOperationState, McpReceiptRow::getStartedAt,
                                    McpReceiptRow::getCompletedAt, McpReceiptRow::getOperationId,
                                    McpReceiptRow::getToolName)
                            .eq(McpReceiptRow::getJournalKey, kind)
                            .eq(McpReceiptRow::getOperationKey, key));
            if (row == null) return null;
            ObjectNode data = LedgerFields.read(session, "operation", row.getId());
            applyReceiptColumns(data, row);
            return data;
        }
        McpBindingRow row = session.getMapper(McpBindingMapper.class).selectOne(
                new LambdaQueryWrapper<McpBindingRow>()
                        .select(McpBindingRow::getId, McpBindingRow::getEndpoint)
                        .eq(McpBindingRow::getBindingKind, kind)
                        .eq(McpBindingRow::getBindingKey, key));
        if (row == null) return null;
        ObjectNode data = LedgerFields.read(session, "binding", row.getId());
        data.put("endpoint", row.getEndpoint());
        return data;
    }

    private static void applyReceiptColumns(ObjectNode data, McpReceiptRow row) {
        data.put("fingerprint", row.getFingerprint());
        data.put("state", row.getOperationState());
        if (row.getStartedAt() != null) data.put("startedAt", row.getStartedAt());
        if (row.getCompletedAt() != null) data.put("completedAt", row.getCompletedAt());
        if (row.getOperationId() != null) data.put("operationId", row.getOperationId());
        if (row.getToolName() != null) data.put("tool", row.getToolName());
        if ("completed".equals(data.path("state").asText()) && !data.hasNonNull("result")) {
            throw new McpFailure("JOURNAL_UNAVAILABLE");
        }
    }

    /** Append only the result subtree instead of deleting and rewriting all mcp_value rows. */
    public void finish(String journal, String key, String fingerprint, Object result, String completed) {
        transaction(session -> {
            McpReceiptMapper receiptMapper = session.getMapper(McpReceiptMapper.class);
            McpReceiptRow row = receiptMapper.selectOne(
                    new LambdaQueryWrapper<McpReceiptRow>()
                            .select(McpReceiptRow::getId)
                            .eq(McpReceiptRow::getJournalKey, journal)
                            .eq(McpReceiptRow::getOperationKey, key)
                            .eq(McpReceiptRow::getFingerprint, fingerprint)
                            .eq(McpReceiptRow::getOperationState, "unknown")
                            .last("FOR UPDATE"));
            if (row == null) throw new McpFailure("TOOL_RESULT_UNKNOWN");
            long id = row.getId();
            int nextPos = session.getMapper(McpMappers.McpValueMapper.class).nextPosition("operation", id, id);
            LedgerFields.appendField(
                    session, "operation", id, "result", nextPos, JSON.valueToTree(result),
                    this::nextId, orm.insertBatch());
            receiptMapper.update(null, new LambdaUpdateWrapper<McpReceiptRow>()
                    .set(McpReceiptRow::getOperationState, "completed")
                    .set(McpReceiptRow::getCompletedAt, completed)
                    .eq(McpReceiptRow::getId, id));
            return null;
        });
    }

    public List<String> page(String journal, long offset, int limit) {
        return readOnly(session -> session.getMapper(McpReceiptMapper.class)
                .selectPage(
                        McpOrm.offsetPage(offset, limit),
                        new LambdaQueryWrapper<McpReceiptRow>()
                                .select(McpReceiptRow::getOperationKey)
                                .eq(McpReceiptRow::getJournalKey, journal)
                                .orderByAsc(McpReceiptRow::getId))
                .getRecords()
                .stream()
                .map(McpReceiptRow::getOperationKey)
                .toList());
    }

    /** Batch-load a page of receipts in 2 MyBatis-Plus queries (eliminates N+1 per-key DB transactions). */
    public List<ObjectNode> pageReceipts(String journal, long offset, int limit) {
        return readOnly(session -> {
            List<McpReceiptRow> headers = session.getMapper(McpReceiptMapper.class)
                    .selectPage(
                            McpOrm.offsetPage(offset, limit),
                            new LambdaQueryWrapper<McpReceiptRow>()
                                    .select(McpReceiptRow::getId, McpReceiptRow::getFingerprint,
                                            McpReceiptRow::getOperationState, McpReceiptRow::getStartedAt,
                                            McpReceiptRow::getCompletedAt, McpReceiptRow::getOperationId,
                                            McpReceiptRow::getToolName)
                                    .eq(McpReceiptRow::getJournalKey, journal)
                                    .orderByAsc(McpReceiptRow::getId))
                    .getRecords();
            if (headers.isEmpty()) return List.of();
            List<Long> ids = headers.stream().map(McpReceiptRow::getId).toList();
            Map<Long, ObjectNode> fieldsById = LedgerFields.readMany(session, "operation", ids);
            List<ObjectNode> out = new ArrayList<>(headers.size());
            for (McpReceiptRow h : headers) {
                ObjectNode data = fieldsById.getOrDefault(h.getId(), JSON.createObjectNode());
                applyReceiptColumns(data, h);
                out.add(data);
            }
            return out;
        });
    }

    private static boolean isDuplicateKey(Throwable failure) {
        if (failure instanceof DuplicateKeyException) return true;
        for (Throwable cur = failure; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sql) {
                if (sql.getErrorCode() == 1062 || "23505".equals(sql.getSQLState())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String stringColumn(Map<String, Object> row, String key) {
        Object val = lookupColumn(row, key);
        return val == null ? null : val.toString();
    }

    private static long longColumn(Map<String, Object> row, String key) {
        Object val = lookupColumn(row, key);
        if (val instanceof Number number) return number.longValue();
        throw new McpFailure("MCP_CUTOVER_REQUIRED");
    }

    private static Object lookupColumn(Map<String, Object> row, String key) {
        if (row.containsKey(key)) return row.get(key);
        String upper = key.toUpperCase(Locale.ROOT);
        if (row.containsKey(upper)) return row.get(upper);
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    @Override
    public void close() {
        if (pool instanceof HikariDataSource managed) managed.close();
    }
}
