package io.agentstudio.platform.commons.logging;

import com.zaxxer.hikari.HikariDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

/**
 * Request worker only. Never collect SQL text, bindings, identifiers, exceptions or result data.
 * Times are cumulative, not additive. In particular, connection hold time includes SQL execution.
 */
public final class JdbcTiming implements AutoCloseable {
    private static final ThreadLocal<JdbcTiming> CURRENT = new ThreadLocal<>();

    private final JdbcTiming previous = CURRENT.get();
    private HikariDataSource pool;
    private long acquireNs, heldNs, sqlNs, transactionNs;
    private int borrows, borrowFailures, statements, statementFailures, commits, rollbacks;

    private JdbcTiming() {}

    // Ordered, non-overlapping checkpoints on the request thread. Fixed labels only.
    public enum TurnPhase { AUTH, VALIDATE, CREATE, RESUME, CLAIM, CURSOR, CONTEXT, SAVE, DISPATCH, ACK, MATCH }
    private long previousMark = System.nanoTime();
    private int previousStatements;
    private StringBuilder phases, serverTiming;
    private int previewChars = -1, deltaCount;

    // PATCH only. AUTH includes admission and dispatch up to the authenticated handler.
    // The four counts are JDBC execute calls, not row counts or packets. Transactions stay separate.
    public enum SavePhase {
        AUTH, REQUEST, API_REPLAY, CURRENT, CANONICAL, VALIDATE, STORE_REPLAY, FREEZE,
        TX_REPLAY, WRITE, LINKS, RECEIPT, COMMIT, PRELOAD, RESPONSE
    }
    private long saveSince = previousMark;
    private int queries, writes, batches, other;
    private SavePhase activeSave;
    private StringBuilder savePhases;

    /** Request log only. Do not include save metrics in the turn Server-Timing header. */
    public static void beginAgentSave() {
        var scope = CURRENT.get();
        if (scope == null) return;
        scope.savePhases = new StringBuilder(" agentSavePhasesUsQWBO=");
        scope.activeSave = SavePhase.AUTH;
        savePhase(SavePhase.REQUEST);
    }

    public static void savePhase(SavePhase next) {
        var scope = CURRENT.get();
        if (scope == null || scope.activeSave == null) return;
        long now = System.nanoTime();
        if (scope.activeSave != SavePhase.AUTH) scope.savePhases.append(',');
        scope.savePhases.append(scope.activeSave).append(':')
                .append(TimeUnit.NANOSECONDS.toMicros(now - scope.saveSince))
                .append('/').append(scope.queries).append('/').append(scope.writes)
                .append('/').append(scope.batches).append('/').append(scope.other);
        scope.queries = scope.writes = scope.batches = scope.other = 0;
        scope.saveSince = now;
        scope.activeSave = next;
    }

    public static void finishAgentSave() {
        savePhase(null);
    }

    /** Numeric counts only, scoped to an authorised workbench response. */
    public static void recordReplyCounts(int previewChars, int deltaCount) {
        var scope = CURRENT.get();
        if (scope == null) return;
        scope.previewChars = previewChars;
        scope.deltaCount = deltaCount;
    }

    public static void mark(TurnPhase phase) {
        var scope = CURRENT.get();
        if (scope == null) return;
        if (scope.phases == null) {
            if (phase != TurnPhase.AUTH) return; // Only instrument workbench submission routes.
            scope.serverTiming = new StringBuilder();
            scope.phases = new StringBuilder(" turnPhasesMsSql=");
        } else {
            scope.phases.append(',');
            scope.serverTiming.append(", ");
        }
        long now = System.nanoTime();
        long duration = TimeUnit.NANOSECONDS.toMillis(now - scope.previousMark);
        scope.serverTiming.append(phase).append(";dur=").append(duration);
        scope.phases.append(phase).append(':')
                .append(duration)
                .append('/').append(scope.statements - scope.previousStatements);
        scope.previousMark = now;
        scope.previousStatements = scope.statements;
    }

    public static void reportTurnTiming(com.sun.net.httpserver.HttpExchange exchange) {
        var timing = CURRENT.get();
        if (timing != null && timing.serverTiming != null)
            exchange.getResponseHeaders().set("Server-Timing", timing.serverTiming.toString());
    }

    public static JdbcTiming begin() {
        var scope = new JdbcTiming();
        CURRENT.set(scope);
        return scope;
    }

    public int borrows() {
        return borrows;
    }

    public int statements() {
        return statements;
    }

    @Override
    public void close() {
        if (previous == null) CURRENT.remove();
        else CURRENT.set(previous);
    }

    /** Background work and maintenance use the original connection with no proxy. */
    public static Connection borrow(DataSource source) throws SQLException {
        var scope = CURRENT.get();
        return scope == null ? source.getConnection() : scope.acquire(source);
    }

    /** Wrap a DataSource so Spring DataSourceTransactionManager and MyBatis reuse JdbcTiming. */
    public static DataSource wrap(DataSource target) {
        if (target == null) return null;
        if (Proxy.isProxyClass(target.getClass())
                && Proxy.getInvocationHandler(target) instanceof ObservedDataSource) {
            return target;
        }
        return (DataSource)
                Proxy.newProxyInstance(
                        JdbcTiming.class.getClassLoader(),
                        new Class<?>[] {DataSource.class},
                        new ObservedDataSource(target));
    }

    private record ObservedDataSource(DataSource target)
            implements java.lang.reflect.InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if ("getConnection".equals(method.getName()) && (args == null || args.length == 0)) {
                return borrow(target);
            }
            if ("equals".equals(method.getName())) return proxy == args[0];
            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
            if ("toString".equals(method.getName())) return "ObservedDataSource[" + target + "]";
            if ("unwrap".equals(method.getName())
                    && args != null
                    && args.length == 1
                    && args[0] instanceof Class<?> type
                    && type.isInstance(target)) {
                return target;
            }
            if ("isWrapperFor".equals(method.getName())
                    && args != null
                    && args.length == 1
                    && args[0] instanceof Class<?> type
                    && type.isInstance(target)) {
                return true;
            }
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException error) {
                throw error.getCause();
            }
        }
    }

    private Connection acquire(DataSource source) throws SQLException {
        if (source instanceof HikariDataSource hikari) pool = hikari;
        long start = System.nanoTime();
        Connection connection;
        try {
            connection = source.getConnection();
            borrows++;
        } catch (SQLException | RuntimeException failure) {
            borrowFailures++;
            throw failure;
        } finally {
            acquireNs += System.nanoTime() - start;
        }
        try {
            return observe(connection);
        } catch (RuntimeException | Error failure) {
            try {
                connection.close();
            } catch (SQLException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    private Connection observe(Connection connection) {
        long acquired = System.nanoTime();
        return (Connection)
                Proxy.newProxyInstance(
                        JdbcTiming.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        new java.lang.reflect.InvocationHandler() {
                            private boolean returned;

                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args)
                                    throws Throwable {
                                return switch (method.getName()) {
                                    case "close", "abort" -> {
                                        try {
                                            yield call(connection, proxy, method, args);
                                        } finally {
                                            if (!returned) heldNs += System.nanoTime() - acquired;
                                            returned = true;
                                        }
                                    }
                                    case "setAutoCommit", "commit", "rollback" -> {
                                        if (method.getName().equals("commit")) commits++;
                                        if (method.getName().equals("rollback")) rollbacks++;
                                        long start = System.nanoTime();
                                        try {
                                            yield call(connection, proxy, method, args);
                                        } finally {
                                            transactionNs += System.nanoTime() - start;
                                        }
                                    }
                                    case "prepareStatement", "createStatement", "prepareCall" ->
                                            observeStatement(
                                                    (Connection) proxy,
                                                    method.getReturnType(),
                                                    (Statement)
                                                            call(connection, proxy, method, args));
                                    default -> call(connection, proxy, method, args);
                                };
                            }
                        });
    }

    private Object observeStatement(Connection owner, Class<?> type, Statement statement) {
        return Proxy.newProxyInstance(
                JdbcTiming.class.getClassLoader(),
                new Class<?>[] {type},
                (proxy, method, args) -> {
                    if (method.getName().equals("getConnection")) {
                        // Preserve the driver's closed-statement check.
                        call(statement, proxy, method, args);
                        return owner;
                    }
                    if (!method.getName().startsWith("execute"))
                        return call(statement, proxy, method, args);
                    // Count driver calls, including an entire executeBatch as one call.
                    statements++;
                    switch (method.getName()) {
                        case "executeQuery" -> queries++;
                        case "executeUpdate", "executeLargeUpdate" -> writes++;
                        case "executeBatch", "executeLargeBatch" -> batches++;
                        default -> other++;
                    }
                    long start = System.nanoTime();
                    try {
                        return call(statement, proxy, method, args);
                    } catch (Throwable failure) {
                        statementFailures++;
                        throw failure;
                    } finally {
                        sqlNs += System.nanoTime() - start;
                    }
                });
    }

    private static Object call(Object target, Object proxy, Method method, Object[] args)
            throws Throwable {
        switch (method.getName()) {
            case "equals":
                return proxy == args[0];
            case "hashCode":
                return System.identityHashCode(proxy);
            case "toString":
                return target instanceof Connection
                        ? "Observed JDBC Connection"
                        : "Observed JDBC Statement";
            case "unwrap":
                if (args[0] instanceof Class<?> type && type.isInstance(proxy)) return proxy;
                break;
            case "isWrapperFor":
                if (args[0] instanceof Class<?> type && type.isInstance(proxy)) return true;
                break;
        }
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }

    public String fields() {
        return " dbScope=handler dbBorrows="
                + borrows
                + " dbBorrowFailures="
                + borrowFailures
                + " dbAcquireMs="
                + TimeUnit.NANOSECONDS.toMillis(acquireNs)
                + " dbHeldMs="
                + TimeUnit.NANOSECONDS.toMillis(heldNs)
                + " dbStatements="
                + statements
                + " dbStatementFailures="
                + statementFailures
                + " dbSqlMs="
                + TimeUnit.NANOSECONDS.toMillis(sqlNs)
                + " dbCommitAttempts="
                + commits
                + " dbRollbackAttempts="
                + rollbacks
                + " dbTransactionMs="
                + TimeUnit.NANOSECONDS.toMillis(transactionNs)
                + poolFields()
                + (savePhases == null ? "" : savePhases.toString())
                + (phases == null ? "" : phases.toString())
                + (previewChars < 0 ? "" : " replyPreviewChars=" + previewChars + " deltaCount=" + deltaCount);
    }

    private String poolFields() {
        var metrics = pool == null ? null : pool.getHikariPoolMXBean();
        if (metrics == null) return " dbPool=not_collected";
        return " dbPoolActive="
                + metrics.getActiveConnections()
                + " dbPoolIdle="
                + metrics.getIdleConnections()
                + " dbPoolWaiting="
                + metrics.getThreadsAwaitingConnection()
                + " dbPoolTotal="
                + metrics.getTotalConnections()
                + " dbPoolMax="
                + pool.getMaximumPoolSize();
    }
}
