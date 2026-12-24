package io.agentstudio.eval.persistence;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;

import io.agentstudio.eval.config.EvalSettings;
import io.agentstudio.eval.persistence.mapper.EvalExperimentMapper;
import io.agentstudio.eval.persistence.mapper.EvalHumanReviewMapper;
import io.agentstudio.eval.persistence.mapper.EvalIdempotencyMapper;
import io.agentstudio.eval.persistence.mapper.EvalSkillRunMapper;
import io.agentstudio.eval.persistence.mapper.EvalSkillSuiteMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteMapper;
import io.agentstudio.eval.persistence.mapper.EvalSuiteVersionMapper;
import io.agentstudio.eval.persistence.mapper.EvalValueMapper;

import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Function;

import javax.sql.DataSource;

/**
 * MyBatis-Plus shares the evaluation DataSource with Spring transactions. A failed write
 * rolls back before the idempotency lookup starts its next transaction.
 */
public final class EvalOrm {
    private final SqlSessionTemplate sessions;
    private final TransactionTemplate reads;
    private final TransactionTemplate writes;
    private final EvalValues values;
    private final int maxPageSize;

    public EvalOrm(SqlSessionTemplate sessions, PlatformTransactionManager transactions,
            EvalSettings.Database database) {
        this.sessions = sessions;
        reads = new TransactionTemplate(transactions);
        reads.setReadOnly(true);
        writes = new TransactionTemplate(transactions);
        values = new EvalValues(database);
        maxPageSize = database.maxPageSize();
    }

    /** The offline migration needs the same mapper configuration without an HTTP application. */
    public static EvalOrm standalone(DataSource dataSource, EvalSettings.Database database) {
        return new EvalOrm(new SqlSessionTemplate(sessionFactory(dataSource, database)),
                new DataSourceTransactionManager(dataSource), database);
    }

    public static SqlSessionFactory sessionFactory(DataSource dataSource, EvalSettings.Database database) {
        Environment env = new Environment("studio-eval", new SpringManagedTransactionFactory(), dataSource);
        MybatisConfiguration config = new MybatisConfiguration(env);
        config.setLogImpl(NoLoggingImpl.class);
        GlobalConfigUtils.getGlobalConfig(config).setBanner(false);
        config.setMapUnderscoreToCamelCase(true);
        config.setCallSettersOnNulls(true);
        config.setLocalCacheScope(LocalCacheScope.STATEMENT);
        config.setCacheEnabled(false);
        config.setDefaultStatementTimeout(database.statementTimeoutSeconds());

        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.MYSQL);
        pagination.setMaxLimit(database.maxPageSize().longValue());
        interceptor.addInnerInterceptor(pagination);
        config.addInterceptor(interceptor);

        config.addMapper(EvalSuiteMapper.class);
        config.addMapper(EvalSuiteVersionMapper.class);
        config.addMapper(EvalExperimentMapper.class);
        config.addMapper(EvalHumanReviewMapper.class);
        config.addMapper(EvalIdempotencyMapper.class);
        config.addMapper(EvalSkillSuiteMapper.class);
        config.addMapper(EvalSkillRunMapper.class);
        config.addMapper(EvalValueMapper.class);

        return new MybatisSqlSessionFactoryBuilder().build(config);
    }

    EvalValues values() {
        return values;
    }

    int maxPageSize() {
        return maxPageSize;
    }

    public <T> T read(Function<SqlSession, T> action) {
        return reads.execute(status -> action.apply(sessions));
    }

    public <T> T inTransaction(Function<SqlSession, T> action) {
        return writes.execute(status -> action.apply(sessions));
    }
}
