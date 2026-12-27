package io.agentstudio.mcp.storage;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Function;
import javax.sql.DataSource;

/**
 * MyBatis-Plus 3.5.12 + mybatis-spring ORM context for studio-mcp.
 * Shares HikariCP connections with Spring DataSourceTransactionManager and enforces
 * REPEATABLE_READ isolation for transactional claims and cutover verification.
 */
final class McpOrm {
    private final SqlSessionTemplate sessions;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;
    private final int insertBatch;

    McpOrm(DataSource dataSource, int statementTimeoutSeconds, int maxPageSize, int insertBatch) {
        SqlSessionFactory factory = sessionFactory(dataSource, statementTimeoutSeconds, maxPageSize);
        this.sessions = new SqlSessionTemplate(factory);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        this.reads = new TransactionTemplate(txManager);
        this.reads.setReadOnly(true);
        this.writes = new TransactionTemplate(txManager);
        this.writes.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.insertBatch = insertBatch;
    }

    private static SqlSessionFactory sessionFactory(
            DataSource dataSource, int statementTimeoutSeconds, int maxPageSize) {
        Environment env = new Environment("studio-mcp", new SpringManagedTransactionFactory(), dataSource);
        MybatisConfiguration config = new MybatisConfiguration(env);
        // Never emit SQL parameter values or tool payloads into logs.
        config.setLogImpl(NoLoggingImpl.class);
        GlobalConfigUtils.getGlobalConfig(config).setBanner(false);
        config.setMapUnderscoreToCamelCase(true);
        config.setCallSettersOnNulls(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setCacheEnabled(false);
        config.setDefaultStatementTimeout(statementTimeoutSeconds);

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit((long) maxPageSize);
        interceptor.addInnerInterceptor(pagination);
        config.addInterceptor(interceptor);

        config.addMapper(McpMappers.RateLimitMapper.class);
        config.addMapper(McpMappers.McpCutoverMapper.class);
        config.addMapper(McpMappers.McpBindingMapper.class);
        config.addMapper(McpMappers.McpReceiptMapper.class);
        config.addMapper(McpMappers.McpValueMapper.class);
        return new MybatisSqlSessionFactoryBuilder().build(config);
    }

    int insertBatch() {
        return insertBatch;
    }

    <T> T readOnly(Function<SqlSession, T> action) {
        return reads.execute(status -> action.apply(sessions));
    }

    <T> T transaction(Function<SqlSession, T> action) {
        return writes.execute(status -> action.apply(sessions));
    }

    static <T> Page<T> offsetPage(long offset, long limit) {
        return new Page<T>(1L, limit, false) {
            @Override
            public long offset() {
                return Math.max(0L, offset);
            }
        };
    }
}
