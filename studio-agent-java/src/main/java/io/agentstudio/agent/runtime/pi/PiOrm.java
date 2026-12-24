package io.agentstudio.agent.runtime.pi;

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
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;

/** Spring-managed MyBatis-Plus + TransactionTemplate harness for Pi session persistence. */
final class PiOrm {
    private final DataSource dataSource;
    private final SqlSessionTemplate sessions;
    private final TransactionTemplate writes;

    PiOrm(DataSource dataSource, int statementTimeoutSeconds) {
        this.dataSource = dataSource;
        SqlSessionFactory factory = sessionFactory(dataSource, statementTimeoutSeconds);
        this.sessions = new SqlSessionTemplate(factory);
        var txManager = new DataSourceTransactionManager(dataSource);
        this.writes = new TransactionTemplate(txManager);
        this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    private static SqlSessionFactory sessionFactory(DataSource dataSource, int statementTimeoutSeconds) {
        var env = new Environment("studio-pi", new SpringManagedTransactionFactory(), dataSource);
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
        pagination.setMaxLimit(500L);
        plugins.addInnerInterceptor(pagination);
        config.addInterceptor(plugins);

        config.addMapper(PiMappers.PiCutoverMapper.class);
        config.addMapper(PiMappers.PiSessionMapper.class);
        config.addMapper(PiMappers.PiEntryMapper.class);
        config.addMapper(PiMappers.PiToolCallMapper.class);
        config.addMapper(PiMappers.PiToolArgumentMapper.class);
        return new MybatisSqlSessionFactoryBuilder().build(config);
    }

    SqlSessionTemplate sessions() {
        return sessions;
    }

    <M> M mapper(Class<M> type) {
        return sessions.getMapper(type);
    }

    <T> T transaction(PiDatabase.Work<T> work) {
        try {
            return writes.execute(status -> {
                Connection connection = DataSourceUtils.getConnection(dataSource);
                try {
                    return work.apply(connection);
                } catch (RuntimeException unchecked) {
                    throw unchecked;
                } catch (Exception checked) {
                    throw new CheckedFailure(checked);
                } finally {
                    DataSourceUtils.releaseConnection(connection, dataSource);
                }
            });
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Pi session storage operation unconfirmed");
        }
    }

    private static final class CheckedFailure extends RuntimeException {
        CheckedFailure(Exception cause) {
            super(cause);
        }
    }
}
