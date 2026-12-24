package io.agentstudio.platform.persistence;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;

import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.*;
import java.util.*;

import javax.sql.DataSource;

public final class Jdbc {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Jdbc.class);
    private static volatile int queryTimeoutSeconds = 10;
    private static volatile long slowQueryMs = 300L;

    public static void configureTimeouts(int timeoutSeconds, long slowThresholdMs) {
        if (timeoutSeconds > 0) queryTimeoutSeconds = timeoutSeconds;
        if (slowThresholdMs > 0) slowQueryMs = slowThresholdMs;
    }

    private static void timing(String operation, long start) {
        long ms = (System.nanoTime() - start) / 1_000_000;
        if (ms >= slowQueryMs) LOG.warn("database_slow operation={} durationMs={}", operation, ms);
    }

    public interface Work<T> {
        T run(Connection c) throws Exception;
    }

    public final DataSource source;

    public final PlatformSchema schema;

    private final DataSource managedSource;
    private final PlatformTransactionManager transactionManager;
    private final TransactionTemplate transactions;
    private final SqlSessionTemplate sessions;

    public Jdbc(DataSource source) {
        this(source, PlatformSchema.CURRENT);
    }

    public Jdbc(DataSource source, PlatformSchema schema) {
        this(source, schema, JdbcTiming.wrap(source));
    }

    private Jdbc(DataSource rawSource, PlatformSchema schema, DataSource observed) {
        this(
                rawSource,
                schema,
                new DataSourceTransactionManager(observed),
                new SqlSessionTemplate(PlatformOrm.buildSessionFactory(observed)));
    }

    public Jdbc(
            DataSource source,
            PlatformSchema schema,
            PlatformTransactionManager transactionManager,
            SqlSessionTemplate sessions) {
        this.schema = schema;
        this.source = source;
        this.transactionManager = Objects.requireNonNull(transactionManager);
        this.managedSource =
                transactionManager instanceof DataSourceTransactionManager dtm
                                && dtm.getDataSource() != null
                        ? dtm.getDataSource()
                        : JdbcTiming.wrap(source);
        this.transactions = new TransactionTemplate(this.transactionManager);
        this.sessions = Objects.requireNonNull(sessions);
    }

    public PlatformTransactionManager transactionManager() {
        return transactionManager;
    }

    public SqlSessionTemplate sessions() {
        return sessions;
    }

    public <M> M mapper(Class<M> type) {
        return sessions.getMapper(type);
    }

    public Connection connection() throws SQLException {
        long start = System.nanoTime();
        try {
            return JdbcTiming.borrow(source);
        } finally {
            timing("acquire", start);
        }
    }

    public static Object document(Connection c, Object raw) throws SQLException {
        return RelationalValues.store(c, raw);
    }

    public <T> T read(Work<T> work) throws Exception {
        long start = System.nanoTime();
        Connection c = DataSourceUtils.getConnection(managedSource);
        timing("acquire", start);
        try {
            return work.run(c);
        } finally {
            DataSourceUtils.releaseConnection(c, managedSource);
        }
    }

    public <T> T tx(Work<T> work) throws Exception {
        try {
            return transactions.execute(
                    status -> {
                        Connection c = DataSourceUtils.getConnection(managedSource);
                        SqlSessionTemplate previous = PlatformOrm.bindSessions(sessions);
                        try {
                            return work.run(c);
                        } catch (RuntimeException unchecked) {
                            throw unchecked;
                        } catch (Exception checked) {
                            throw new CheckedTxException(checked);
                        } finally {
                            PlatformOrm.restoreSessions(previous);
                            DataSourceUtils.releaseConnection(c, managedSource);
                        }
                    });
        } catch (CheckedTxException boxed) {
            throw boxed.cause;
        } catch (TransactionSystemException failed) {
            if (failed.getCause() instanceof Exception cause) throw cause;
            throw failed;
        }
    }

    private static final class CheckedTxException extends RuntimeException {
        final Exception cause;

        CheckedTxException(Exception cause) {
            super(cause);
            this.cause = cause;
        }
    }

    @FunctionalInterface
    public interface Admission {
        void check(Connection c) throws Exception;
    }

    /** Reuse the connection, but commit admission counters independently of the business write. */
    public <T> T txAfter(Admission admission, Work<T> work) throws Exception {
        if (admission == null) return tx(work);
        try (var c = connection()) {
            if (!c.getAutoCommit()) throw new SQLException("Admission requires autocommit");
            admission.check(c);
            c.setAutoCommit(false);
            try {
                T value = work.run(c);
                c.commit();
                return value;
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    public static PreparedStatement statement(Connection c, String sql, Object... args)
            throws SQLException {
        var s = c.prepareStatement(RelationalValues.predicates(c, sql));
        s.setQueryTimeout(queryTimeoutSeconds);
        for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
        return s;
    }

    public static int update(Connection c, String sql, Object... args) throws SQLException {
        if (sql.startsWith("INSERT INTO studio_")) {
            int opening = sql.indexOf('(');
            if (opening < 0) throw new SQLException("Insert column list required");
            if (!sql.substring(0, opening).contains(".")) {
                // Domain views expose the numeric key separately from historical business IDs.
                int columns = opening;
                int values = sql.indexOf("VALUES", columns);
                String key = sql.substring(0, opening).stripTrailing().endsWith("_view")
                        ? "studio_row_id" : "id";
                if (columns < 0 || values < 0)
                    throw new SQLException("Expected a single-row insert");
                int first = sql.indexOf('(', values);
                sql =
                        sql.substring(0, columns + 1)
                                + key
                                + ","
                                + sql.substring(columns + 1, first + 1)
                                + "?,"
                                + sql.substring(first + 1);
                Object[] bound = new Object[args.length + 1];
                bound[0] = StudioIds.next();
                System.arraycopy(args, 0, bound, 1, args.length);
                args = bound;
            }
        }
        long start = System.nanoTime();
        try (var s = statement(c, sql, args)) {
            return s.executeUpdate();
        } finally {
            timing("update", start);
        }
    }

    public static List<Map<String, Object>> rows(Connection c, String sql, Object... args)
            throws SQLException {
        long start = System.nanoTime();
        long prepared = 0, executed = 0, decoded = 0;
        int count = -1;
        try (var s = statement(c, sql, args)) {
            prepared = System.nanoTime();
            try (var r = s.executeQuery()) {
                executed = System.nanoTime();
                var result = rows(r);
                decoded = System.nanoTime();
                count = result.size();
                RelationalValues.hydrate(
                        c, result, sql.contains("FOR UPDATE") || sql.contains("FOR SHARE"));
                return result;
            }
        } finally {
            long end = System.nanoTime();
            long duration = (end - start) / 1_000_000;
            if (duration >= slowQueryMs) {
                // With a buffered driver executeQuery also waits for the result transfer.
                if (prepared == 0) prepared = end;
                if (executed == 0) executed = end;
                if (decoded == 0) decoded = end;
                LOG.warn("database_slow operation=read durationMs={} rows={} prepareMs={}"
                                + " jdbcExecuteMs={} decodeMs={} hydrateAndCloseMs={}",
                        duration, count, (prepared - start) / 1_000_000,
                        (executed - prepared) / 1_000_000, (decoded - executed) / 1_000_000,
                        (end - decoded) / 1_000_000);
            }
        }
    }

    public static List<Map<String, Object>> rows(ResultSet r) throws SQLException {
        var out = new ArrayList<Map<String, Object>>();
        var md = r.getMetaData();
        while (r.next()) {
            var row = new LinkedHashMap<String, Object>();
            for (int i = 1; i <= md.getColumnCount(); i++)
                row.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), r.getObject(i));
            out.add(row);
        }
        return out;
    }

    public static Map<String, Object> one(Connection c, String sql, Object... args)
            throws SQLException {
        var rows = rows(c, sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public static String text(Map<String, Object> row, String key) {
        return row == null || row.get(key) == null ? "" : row.get(key).toString();
    }

    public static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    public static boolean yes(Map<String, Object> row, String key) {
        var v = row.get(key);
        return Boolean.TRUE.equals(v) || v instanceof Number && ((Number) v).intValue() != 0;
    }

    public static String id() {
        return UUID.randomUUID().toString();
    }

    public static String json(Object value) throws Exception {
        return ConfigurationStore.JSON.writeValueAsString(value);
    }

    public static JsonNode node(Object value) {
        return ConfigurationStore.JSON.valueToTree(value);
    }

    /** An audit record needs stable identifiers only, never credentials or profile fields. */
    public interface AuditActor {
        String tenantId();

        String spaceId();

        String userId();
    }

    public static void audit(Connection c, AuditActor a, String action, String target)
            throws Exception {
        String trace = org.slf4j.MDC.get("requestId");
        if (trace != null) {
            update(
                    c,
                    "INSERT INTO studio_iam_audit_view"
                        + " (id,tenant_id,space_id,user_id,action,target_id,created_at,request_id)"
                        + " VALUES (?,?,?,?,?,?,?,?)",
                    id(),
                    a.tenantId(),
                    a.spaceId(),
                    a.userId(),
                    action,
                    target,
                    System.currentTimeMillis(),
                    trace);
            return;
        }
        update(
                c,
                "INSERT INTO studio_iam_audit_view"
                        + " (id,tenant_id,space_id,user_id,action,target_id,created_at) VALUES"
                        + " (?,?,?,?,?,?,?)",
                id(),
                a.tenantId(),
                a.spaceId(),
                a.userId(),
                action,
                target,
                System.currentTimeMillis());
    }

    public static ConfigurationStore.Failure fail(int status, String code) {
        return new ConfigurationStore.Failure(status, code);
    }

    public static String required(JsonNode n, String key, int max) {
        if (!n.path(key).isTextual()
                || n.path(key).asText().isBlank()
                || n.path(key).asText().length() > max)
            throw fail(400, "INVALID_" + key.toUpperCase(Locale.ROOT));
        return n.path(key).asText().trim();
    }

    public static String secret(JsonNode n, String key, int max) {
        if (!n.path(key).isTextual()
                || n.path(key).asText().isEmpty()
                || n.path(key).asText().length() > max)
            throw fail(400, "INVALID_" + key.toUpperCase(Locale.ROOT));
        return n.path(key).asText();
    }

    public static void fields(JsonNode n, String... allowed) {
        if (!n.isObject()) throw fail(400, "INVALID_JSON_OBJECT");
        Set<String> keys = Set.of(allowed);
        n.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!keys.contains(k)) throw fail(400, "UNEXPECTED_FIELD");
                        });
    }
}
