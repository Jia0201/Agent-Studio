package io.agentstudio.agent.runtime.gateway.storage;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;

/** Spring-managed MyBatis-Plus + TransactionTemplate harness for runtime gateway persistence. */
public final class RuntimeOrm {
    private final DataSource dataSource;
    private final SqlSessionFactory sqlSessionFactory;
    private final SqlSessionTemplate sessions;
    private final PlatformTransactionManager transactionManager;
    private final TransactionTemplate writes;

    public RuntimeOrm(DataSource dataSource, int statementTimeoutSeconds) {
        this(dataSource, statementTimeoutSeconds, false);
    }

    public RuntimeOrm(DataSource dataSource, int statementTimeoutSeconds, boolean measureStatements) {
        // Avoid redundant autoCommit=true reset COMMIT roundtrip right before returning/closing a connection
        // after Spring's DataSourceTransactionManager has already committed or rolled back.
        this.dataSource = elidePostTxAutoCommitReset(dataSource, measureStatements);
        this.sqlSessionFactory = buildSessionFactory(this.dataSource, statementTimeoutSeconds);
        this.sessions = new SqlSessionTemplate(sqlSessionFactory);
        this.transactionManager = new DataSourceTransactionManager(this.dataSource);
        this.writes = new TransactionTemplate(transactionManager);
    }

    private static DataSource elidePostTxAutoCommitReset(DataSource target, boolean measureStatements) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    Object res = invokeUnwrapped(method, target, args);
                    if ("getConnection".equals(method.getName()) && res instanceof Connection raw) {
                        boolean[] completed = {false};
                        int[] calls = measureStatements ? new int[1] : null;
                        return Proxy.newProxyInstance(
                                Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class},
                                (cp, cm, ca) -> {
                                    String name = cm.getName();
                                    if ("commit".equals(name) || "rollback".equals(name)) {
                                        completed[0] = true;
                                        return invokeUnwrapped(cm, raw, ca);
                                    }
                                    if ("setAutoCommit".equals(name)
                                            && ca != null
                                            && Boolean.TRUE.equals(ca[0])
                                            && completed[0]) {
                                        completed[0] = false;
                                        return null;
                                    }
                                    if ("setAutoCommit".equals(name)) completed[0] = false;
                                    Object value = invokeUnwrapped(cm, raw, ca);
                                    if (calls != null) {
                                        if ("prepareStatement".equals(name) && value instanceof PreparedStatement stmt)
                                            return measured(stmt, calls);
                                        if ("close".equals(name) && calls[0] > 0) {
                                            org.slf4j.LoggerFactory.getLogger(RuntimeOrm.class)
                                                    .info("runtime_jdbc dbStatements={}", calls[0]);
                                            calls[0] = 0;
                                        }
                                    }
                                    return value;
                                });
                    }
                    return res;
                });
    }

    // Test profile only. Count JDBC executions per checkout, never SQL, parameters or result data.
    private static PreparedStatement measured(PreparedStatement statement, int[] calls) {
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
                    if (method.getName().startsWith("execute")) calls[0]++;
                    return invokeUnwrapped(method, statement, args);
                });
    }

    private static Object invokeUnwrapped(java.lang.reflect.Method method, Object target, Object[] args)
            throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    public static SqlSessionFactory buildSessionFactory(DataSource dataSource, int statementTimeoutSeconds) {
        var env = new Environment("studio-runtime", new SpringManagedTransactionFactory(), dataSource);
        var config = new MybatisConfiguration(env);
        config.setLogImpl(NoLoggingImpl.class);
        GlobalConfigUtils.getGlobalConfig(config).setBanner(false);
        config.setMapUnderscoreToCamelCase(true);
        config.setCallSettersOnNulls(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setCacheEnabled(false);
        config.setDefaultStatementTimeout(Math.max(1, statementTimeoutSeconds));

        var plugins = new MybatisPlusInterceptor();
        var pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(1000L);
        plugins.addInnerInterceptor(pagination);
        config.addInterceptor(plugins);

        config.addMapper(RuntimeMappers.SessionMapper.class);
        config.addMapper(RuntimeMappers.RunMapper.class);
        config.addMapper(RuntimeMappers.EventMapper.class);
        config.addMapper(RuntimeMappers.MessageMapper.class);
        config.addMapper(RuntimeMappers.CheckpointMapper.class);
        config.addMapper(RuntimeMappers.CompactionPolicyMapper.class);
        config.addMapper(RuntimeMappers.CompactionRecordMapper.class);
        return new MybatisSqlSessionFactoryBuilder().build(config);
    }

    public SqlSessionFactory sqlSessionFactory() { return sqlSessionFactory; }
    public SqlSessionTemplate sessions() { return sessions; }
    public PlatformTransactionManager transactionManager() { return transactionManager; }
    public DataSource dataSource() { return dataSource; }

    <M> M mapper(Class<M> type) {
        return sessions.getMapper(type);
    }

    @FunctionalInterface
    interface ConnectionWork<T> {
        T apply(Connection connection) throws Exception;
    }

    <T> T inTransaction(ConnectionWork<T> work) throws Exception {
        try {
            return writes.execute(status -> {
                Connection connection = DataSourceUtils.getConnection(dataSource);
                try {
                    return work.apply(connection);
                } catch (RuntimeException unchecked) {
                    throw unchecked;
                } catch (Exception checked) {
                    throw new CheckedBox(checked);
                } finally {
                    DataSourceUtils.releaseConnection(connection, dataSource);
                }
            });
        } catch (CheckedBox boxed) {
            throw boxed.cause;
        }
    }

    <T> T inRead(ConnectionWork<T> work) throws Exception {
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            return work.apply(connection);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    private static final class CheckedBox extends RuntimeException {
        final Exception cause;
        CheckedBox(Exception cause) {
            super(cause);
            this.cause = cause;
        }
    }
}
